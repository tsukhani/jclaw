import agents.MediaAccess;
import agents.MediaSwitches;
import agents.MessageHydrator;
import agents.ModelResolver;
import agents.VisionAudioAssembler;
import llm.LlmTypes.ChatMessage;
import llm.LlmTypes.ModelInfo;
import llm.ProviderRegistry;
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
import services.transcription.FfmpegProbe;
import services.video.FrameSampler;
import services.video.MultiImageVideoAdapter;
import services.video.VideoAdapterException;
import services.video.VideoUnderstandingDispatcher;
import services.video.VideoUnderstandingDispatcher.Strategy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * JCLAW-224: strategy routing + the end-to-end splice into the assembled request. The
 * {@code strategyFor} branches are deterministic (capability flags only); the dispatch +
 * pipeline-splice tests sample a real generated clip (guarded on ffmpeg). The text-summary adapter
 * itself is covered by {@code TextSummaryVideoAdapterTest}; where a model is called here, a
 * loopback server answers.
 */
class VideoUnderstandingDispatcherTest extends TransactionalUnitTest {

    @BeforeEach
    void setUp() {
        Fixtures.deleteDatabase();
        ConfigService.clearCache();
        ConfigService.set("provider.test.baseUrl", "http://127.0.0.1:1");
        ConfigService.set("provider.test.apiKey", "sk-test");
        ConfigService.set("provider.test.models",
                // gemini-pro: any video-capable model (supportsVideo from input_modalities) → native
                // video_url. vis: vision-only → frames. txt: text-only → captioned summary. watch: video
                // without vision, which Settings lists as separate switches.
                "[{\"id\":\"gemini-pro\",\"name\":\"Gemini Pro\",\"contextWindow\":1000000,\"maxTokens\":4096,\"supportsVision\":true,\"supportsVideo\":true},"
                        + "{\"id\":\"vis\",\"name\":\"Vis\",\"contextWindow\":128000,\"maxTokens\":4096,\"supportsVision\":true},"
                        + "{\"id\":\"watch\",\"name\":\"Watch\",\"contextWindow\":128000,\"maxTokens\":4096,\"supportsVideo\":true},"
                        + "{\"id\":\"txt\",\"name\":\"Txt\",\"contextWindow\":8000,\"maxTokens\":4096}]");
        ConfigService.clearCache();
        ProviderRegistry.refresh();
    }

    @AfterEach
    void tearDown() {
        ConfigService.clearCache();
    }

    // --- routing: capability flags pick the strategy ---

    @Test
    void routesToNativeVideoWhenSupportsVideo() {
        // Any video-capable model (here Gemini) → native video_url. No Qwen-family special-casing.
        assertEquals(Strategy.NATIVE_VIDEO, VideoUnderstandingDispatcher.strategyFor(agent("gemini-pro")));
    }

    @Test
    void routesToMultiImageWhenVisionOnly() {
        assertEquals(Strategy.MULTI_IMAGE, VideoUnderstandingDispatcher.strategyFor(agent("vis")));
    }

    @Test
    void routesToTextSummaryWhenTextOnly() {
        assertEquals(Strategy.TEXT_SUMMARY, VideoUnderstandingDispatcher.strategyFor(agent("txt")));
    }

    @Test
    void rejectsNonVideoAttachment() {
        var agent = agent("vis");
        var att = imageAttachment(agent);
        assertThrows(VideoAdapterException.class,
                () -> VideoUnderstandingDispatcher.dispatch(att, listed(agent), agent));
    }

    // --- dispatch end-to-end (ffmpeg, no network for native-video / multi-image) ---

    @Test
    void dispatchNativeVideoProducesVideoUrlPart() throws Exception {
        // A video-capable model + a clip within the inline cap → the whole video as a video_url part.
        assumeTrue(FfmpegProbe.isAvailable(), "ffmpeg required");
        var agent = agent("gemini-pro");
        var att = videoAttachmentWithFile(agent, "web", 40); // small generated clip, under the cap
        var parts = VideoUnderstandingDispatcher.dispatch(att, listed(agent), agent);
        assertEquals(1, parts.size(), "native-video is a single video_url part");
        assertEquals("video_url", parts.getFirst().get("type"));
        @SuppressWarnings("unchecked")
        var url = (Map<String, Object>) parts.getFirst().get("video_url");
        assertTrue(String.valueOf(url.get("url")).startsWith("data:video/mp4;base64,"),
                "video_url carries the whole clip as a data URL");
    }

    @Test
    void dispatchOversizeVideoFallsBackToImages() throws Exception {
        // A video-capable model but a clip over the inline cap → frames-as-images (it has vision too).
        assumeTrue(FfmpegProbe.isAvailable(), "ffmpeg required");
        var agent = agent("gemini-pro");
        var att = oversized(videoAttachmentWithFile(agent, "web", 4));

        var parts = overCap(() -> VideoUnderstandingDispatcher.dispatch(att, listed(agent), agent));

        var sampled = FrameSampler.sample(att);
        assertEquals(2, sampled.frames().size(), "a 4-second clip gives two frames");
        assertEquals(MultiImageVideoAdapter.contentParts(sampled.frames(), sampled.durationSeconds()), parts);
    }

    // --- a clip too large to send whole, on a model listed with video but without vision (JF-947) ---

    @Test
    void aClipOneByteOverTheCapReachesAModelWithVideoButNoVisionAsItsStoredSummary() throws Exception {
        assumeTrue(FfmpegProbe.isAvailable(), "ffmpeg required");
        var agent = agent("watch");
        var att = summarized(sized(videoAttachmentWithFile(agent, "web", 4), CAP_BYTES + 1));

        assertEquals(List.of(Map.of("type", "text", "text", SUMMARY)),
                overCap(() -> VideoUnderstandingDispatcher.dispatch(att, listed(agent), agent)));
    }

    @Test
    void aClipExactlyAtTheCapReachesAModelWithVideoButNoVisionWhole() throws Exception {
        assumeTrue(FfmpegProbe.isAvailable(), "ffmpeg required");
        var agent = agent("watch");
        var att = summarized(sized(videoAttachmentWithFile(agent, "web", 4), CAP_BYTES));
        var clip = Files.readAllBytes(AgentService.workspaceRoot().resolve(att.storagePath));

        assertEquals(List.of(Map.of("type", "video_url", "video_url",
                        Map.of("url", "data:video/mp4;base64," + Base64.getEncoder().encodeToString(clip)))),
                overCap(() -> VideoUnderstandingDispatcher.dispatch(att, listed(agent), agent)));
    }

    @Test
    void aClipTooLargeToSendWholeWithNoSummaryReachesAModelWithVideoButNoVisionAsItsFramesCaptioned() throws Exception {
        assumeTrue(FfmpegProbe.isAvailable(), "ffmpeg required");
        captioning(server -> {
            var agent = agent("watch");
            var att = oversized(videoAttachmentWithFile(agent, "web", 4));

            assertEquals(List.of(Map.of("type", "text", "text", CAPTIONED_SUMMARY)),
                    overCap(() -> VideoUnderstandingDispatcher.dispatch(att, listed(agent), agent)));
            assertEquals(3, server.getRequestCount(), "two frames captioned, then the overview");
        });
    }

    @Test
    void aClipTooLargeToSendWholeReachesAModelWithVideoButNoVisionAsTheVideoModelsStoredDescription() throws Exception {
        assumeTrue(FfmpegProbe.isAvailable(), "ffmpeg required");
        interpreting(server -> {
            var agent = agent("watch");
            var att = described(oversized(videoAttachmentWithFile(agent, "web", 4)), WATERFALL, DESCRIBER);

            assertEquals(List.of(Map.of("type", "text", "text", INTERPRETED)),
                    overCap(() -> VideoUnderstandingDispatcher.dispatch(att, listed(agent), agent)));
            assertEquals(0, server.getRequestCount(), "the stored description is reused");
        });
    }

    @Test
    void aClipTooLargeForTheVideoModelTooReachesAModelWithVideoButNoVisionAsItsStoredSummary() throws Exception {
        assumeTrue(FfmpegProbe.isAvailable(), "ffmpeg required");
        interpreting(server -> {
            var agent = agent("watch");
            var att = summarized(oversized(videoAttachmentWithFile(agent, "web", 4)));

            assertEquals(List.of(Map.of("type", "text", "text", SUMMARY)),
                    overCap(() -> VideoUnderstandingDispatcher.dispatch(att, listed(agent), agent)));
            assertEquals(0, server.getRequestCount(), "OpenRouter is sent the whole clip, so the cap holds for it too");
        });
    }

    @Test
    void aClipTooLargeToSendWholeThatNothingCanInterpretReachesAModelWithVideoButNoVisionAsANote() throws Exception {
        assumeTrue(FfmpegProbe.isAvailable(), "ffmpeg required");
        var agent = agent("watch");
        var att = oversized(videoAttachmentWithFile(agent, "web", 4));

        var request = overCap(() -> assembledAs(att, agent));

        assertEquals(withQuestion(request, ChatMessage.user(asked() + "\n\n" + UNINTERPRETED)), request);
    }

    @Test
    void videoCapableChatModelBypassesDedicatedModel() throws Exception {
        // Rule 1 precedence: when the chat model is video-capable, IT handles the video — a dedicated
        // model configured in Settings is NOT consulted. Point a live dedicated model at a mock server
        // and assert the gemini-pro turn produces a native video_url part and never hits it.
        assumeTrue(FfmpegProbe.isAvailable(), "ffmpeg required");
        try (var server = new MockWebServer()) {
            server.start();
            ConfigService.set("provider.openrouter.baseUrl", server.url("/").toString());
            ConfigService.set("provider.openrouter.apiKey", "sk-test");
            ConfigService.set("video.provider", "openrouter");
            ConfigService.set("video.model", "google/gemini-2.5-flash");
            ConfigService.clearCache();

            var agent = agent("gemini-pro"); // video-capable + vision
            var att = videoAttachmentWithFile(agent, "web", 40);
            var parts = VideoUnderstandingDispatcher.dispatch(att, listed(agent), agent);

            assertEquals("video_url", parts.getFirst().get("type"),
                    "video-capable chat model interprets natively, not via the dedicated model");
            assertEquals(0, server.getRequestCount(), "dedicated video model must not be called");
        } finally {
            ConfigService.set("video.provider", "");
            ConfigService.set("video.model", "");
            ConfigService.clearCache();
        }
    }

    @Test
    void dispatchMultiImageProducesImageParts() throws Exception {
        assumeTrue(FfmpegProbe.isAvailable(), "ffmpeg required");
        var agent = agent("vis");
        var att = videoAttachmentWithFile(agent, "web", 40);
        var parts = VideoUnderstandingDispatcher.dispatch(att, listed(agent), agent);
        assertTrue(parts.size() >= 2, "multi-image is a leading text + image parts");
        assertEquals("text", parts.getFirst().get("type"));
        assertEquals("image_url", parts.get(1).get("type"));
    }

    // --- full pipeline: buildMessages collects the bearer, applyVideoForCapability splices ---

    @Test
    void pipelineCollectsBearerAndSplicesForWebConversation() throws Exception {
        assertVideoSplicedForChannel("web");
    }

    @Test
    void pipelineSplicesForTelegramConversation() throws Exception {
        assertVideoSplicedForChannel("telegram");
    }

    private void assertVideoSplicedForChannel(String channel) throws Exception {
        assumeTrue(FfmpegProbe.isAvailable(), "ffmpeg required");
        var agent = agent("vis"); // multi-image
        var att = videoAttachmentWithFile(agent, channel, 40);

        var hydration = MessageHydrator.buildMessages("sys", att.message.conversation);
        var videoBearers = hydration.videoBearers();
        assertEquals(1, videoBearers.size(), "video bearer collected for the " + channel + " turn");

        var spliced = VisionAudioAssembler.applyVideoForCapability(hydration.messages(), videoBearers, agent,
                listed(agent), MediaAccess.of(agent));
        var userMsg = spliced.get(videoBearers.getFirst().chatMessageIndex());
        assertInstanceOf(List.class, userMsg.content(), "content is a parts array");
        @SuppressWarnings("unchecked")
        var parts = (List<Map<String, Object>>) userMsg.content();
        assertTrue(parts.stream().anyMatch(p -> "image_url".equals(p.get("type"))),
                "multi-image image_url parts spliced for " + channel + ": " + parts);
    }

    @Test
    void dedicatedTextInterpretationSplicesAsPlainStringForTextOnlyChatModel() throws Exception {
        // Regression: a text-only chat model (kimi via ollama-cloud) silently ignored an all-text
        // content-PARTS array, so the dedicated model's interpretation never reached it ("I don't see
        // a video"). The splice must keep a pure-text interpretation as a plain content STRING.
        assumeTrue(FfmpegProbe.isAvailable(), "ffmpeg required");
        try (var server = new MockWebServer()) {
            server.start();
            ConfigService.set("provider.openrouter.baseUrl", server.url("/").toString());
            ConfigService.set("provider.openrouter.apiKey", "sk-test");
            ConfigService.set("video.provider", "openrouter");
            ConfigService.set("video.model", "google/gemini-2.5-flash");
            ConfigService.clearCache();
            server.enqueue(new MockResponse.Builder().code(200)
                    .addHeader("Content-Type", "application/json")
                    .body(new Buffer().writeUtf8(
                            "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"A waterfall cascades into a green pool.\"}}]}"))
                    .build());

            var agent = agent("txt"); // text-only chat model → dedicated video model path
            var att = videoAttachmentWithFile(agent, "web", 40);
            var hydration = MessageHydrator.buildMessages("sys", att.message.conversation);
            var videoBearers = hydration.videoBearers();

            var spliced = VisionAudioAssembler.applyVideoForCapability(hydration.messages(), videoBearers, agent,
                    listed(agent), MediaAccess.of(agent));
            var userMsg = spliced.get(videoBearers.getFirst().chatMessageIndex());
            assertInstanceOf(String.class, userMsg.content(),
                    "a pure-text interpretation must splice as a plain string, not a parts array");
            var content = (String) userMsg.content();
            // Framing must steer a text model to relay the description as its own observation
            // rather than disclaim "I can't see videos".
            assertTrue(content.contains("Video description (auto-generated)"), content);
            assertTrue(content.contains("do not tell the user you cannot"), content);
            assertTrue(content.contains("waterfall cascades"), content);
        } finally {
            ConfigService.set("video.provider", "");
            ConfigService.set("video.model", "");
            ConfigService.clearCache();
        }
    }

    // --- a model without vision, such as a fallback (JF-838) ---

    private static final String QUESTION = "what happens in this video?";
    private static final String SUMMARY = """
            Video summary (duration 00:00:04, 2 frames sampled):
            [00:00:00] A test pattern
            [00:00:02] A test pattern""";
    private static final String UNINTERPRETED = "[A video was attached but could not be interpreted. To handle videos, "
            + "pick a video- or image-capable model, set a dedicated video model in Settings → Video Interpretation, "
            + "or enable Image Captioning.]";

    @Test
    void framesSentToAModelWithVisionReachAModelWithoutVisionAsTheVideosSummary() throws Exception {
        assumeTrue(FfmpegProbe.isAvailable(), "ffmpeg required");
        var agent = agent("vis");
        var att = summarized(videoAttachmentWithFile(agent, "web", 4));
        var request = assembled(att, agent);
        assertTrue(pixelParts(request, "image_url") >= 2, "the fixture sends the frames as images");

        assertEquals(withQuestion(request, ChatMessage.user(asked() + "\n\n" + SUMMARY)),
                VisionAudioAssembler.forModel(request, TEXT_ONLY));
    }

    @Test
    void aWholeClipSentToAModelWithVideoReachesAModelWithoutVisionAsItsSummary() throws Exception {
        assumeTrue(FfmpegProbe.isAvailable(), "ffmpeg required");
        var agent = agent("gemini-pro");
        var att = summarized(videoAttachmentWithFile(agent, "web", 4));
        var request = assembled(att, agent);
        assertEquals(1, pixelParts(request, "video_url"), "the fixture sends the whole clip");

        assertEquals(withQuestion(request, ChatMessage.user(asked() + "\n\n" + SUMMARY)),
                VisionAudioAssembler.forModel(request, TEXT_ONLY));
    }

    @Test
    void framesReachAModelWithoutVisionAsANoteWhenNoSummaryCanBeMade() throws Exception {
        assumeTrue(FfmpegProbe.isAvailable(), "ffmpeg required");
        var agent = agent("vis");
        var request = assembled(videoAttachmentWithFile(agent, "web", 4), agent);

        assertEquals(withQuestion(request, ChatMessage.user(asked() + "\n\n" + UNINTERPRETED)),
                VisionAudioAssembler.forModel(request, TEXT_ONLY), "no caption model is set, so no summary can be made");
    }

    @Test
    void aVideoSentToAModelWithoutVisionAsTextIsLeftAsItIs() throws Exception {
        assumeTrue(FfmpegProbe.isAvailable(), "ffmpeg required");
        var agent = agent("txt");
        var request = assembled(summarized(videoAttachmentWithFile(agent, "web", 4)), agent);
        assertEquals(0, pixelParts(request, "image_url") + pixelParts(request, "video_url"));

        assertSame(request, VisionAudioAssembler.forModel(request, TEXT_ONLY));
    }

    @Test
    void aVideoAsTextIsTheDedicatedModelsInterpretationWhenOneIsSetEvenForAModelWithVision() throws Exception {
        assumeTrue(FfmpegProbe.isAvailable(), "ffmpeg required");
        interpreting(server -> {
            var agent = agent("vis");
            var att = summarized(videoAttachmentWithFile(agent, "web", 4));

            assertEquals(List.of(Map.of("type", "text", "text", INTERPRETED)),
                    VideoUnderstandingDispatcher.dispatchAsText(att));
            assertEquals(1, server.getRequestCount());
        });
    }

    @Test
    void aWholeClipIsInterpretedOnceHoweverOftenItsTurnFailsOver() throws Exception {
        assumeTrue(FfmpegProbe.isAvailable(), "ffmpeg required");
        interpreting(server -> {
            var agent = agent("gemini-pro");
            var request = assembled(videoAttachmentWithFile(agent, "web", 4), agent);
            assertEquals(1, pixelParts(request, "video_url"), "the fixture sends the whole clip");
            var expected = withQuestion(request, ChatMessage.user(asked() + "\n\n" + INTERPRETED));

            assertEquals(expected, VisionAudioAssembler.forModel(request, TEXT_ONLY));
            assertEquals(expected, VisionAudioAssembler.forModel(request, TEXT_ONLY));
            assertEquals(1, server.getRequestCount(), "the second failover reuses the first one's interpretation");
        });
    }

    @Test
    void aVideoThePrimaryWasSentAsTheDedicatedModelsTextReachesAFallbackAsThatTextUnasked() throws Exception {
        assumeTrue(FfmpegProbe.isAvailable(), "ffmpeg required");
        interpreting(server -> {
            var agent = agent("vis");
            var video = videoAttachmentWithFile(agent, "web", 4);
            var image = imageBeside(video);
            var request = assembled(video, agent);
            assertEquals(1, pixelParts(request, "image_url"), "the primary got the picture's pixels and the video as text");
            assertEquals(1, server.getRequestCount());

            assertEquals(withQuestion(request, ChatMessage.user(QUESTION + captionBlock(image) + clipNote + "\n\n" + INTERPRETED)),
                    VisionAudioAssembler.forModel(request, TEXT_ONLY));
            assertEquals(1, server.getRequestCount(), "the text the primary got is the text the fallback gets");
        });
    }

    @Test
    void framesWhoseRowIsGoneLeaveAVideoNoteAndTheImageBesideThemAnImageNote() throws Exception {
        assumeTrue(FfmpegProbe.isAvailable(), "ffmpeg required");
        var agent = agent("vis");
        var video = videoAttachmentWithFile(agent, "web", 4);
        var image = imageBeside(video);
        var request = assembled(video, agent);
        assertEquals(3, pixelParts(request, "image_url"), "the fixture sends the picture and two frames");
        deleteRows(video.message);

        assertEquals(withQuestion(request, userParts(
                        Map.of("type", "text", "text", asked() + pathNote(image)),
                        Map.of("type", "text", "text", IMAGE_UNAVAILABLE),
                        Map.of("type", "text", "text", "The following 2 images are evenly-spaced frames sampled from a "
                                + "single video of duration 00:00:04. They are in chronological order at timestamps "
                                + "[00:00:01, 00:00:03]. Treat them as a temporal sequence and describe what happens "
                                + "across the video, not each image in isolation."),
                        Map.of("type", "text", "text", VIDEO_UNAVAILABLE))),
                VisionAudioAssembler.forModel(request, TEXT_ONLY));
    }

    @Test
    void aWholeClipWhoseRowIsGoneLeavesAVideoNoteAfterTheImageNote() throws Exception {
        assumeTrue(FfmpegProbe.isAvailable(), "ffmpeg required");
        var agent = agent("gemini-pro");
        var video = videoAttachmentWithFile(agent, "web", 4);
        var image = imageBeside(video);
        var request = assembled(video, agent);
        assertEquals(1, pixelParts(request, "video_url"), "the fixture sends the whole clip after the picture");
        deleteRows(video.message);

        assertEquals(withQuestion(request, userParts(
                        Map.of("type", "text", "text", asked() + pathNote(image)),
                        Map.of("type", "text", "text", IMAGE_UNAVAILABLE),
                        Map.of("type", "text", "text", VIDEO_UNAVAILABLE))),
                VisionAudioAssembler.forModel(request, TEXT_ONLY));
    }

    // --- a model with vision but no video, such as a fallback (JF-852) ---

    @Test
    void aWholeClipSentToAModelWithVideoReachesAModelWithVisionButNoVideoAsTheFramesAModelWithVisionGets()
            throws Exception {
        assumeTrue(FfmpegProbe.isAvailable(), "ffmpeg required");
        var agent = agent("gemini-pro");
        var att = videoAttachmentWithFile(agent, "web", 4);
        var request = assembled(att, agent);
        assertEquals(1, pixelParts(request, "video_url"), "the fixture sends the whole clip");
        var frames = new ArrayList<Map<String, ?>>();
        frames.add(Map.of("type", "text", "text", asked()));
        var vis = agent("vis");
        frames.addAll(VideoUnderstandingDispatcher.dispatch(att, listed(vis), vis));

        var sent = VisionAudioAssembler.forModel(request, VISION_ONLY);

        assertEquals(withQuestion(request, new ChatMessage(MessageRole.USER.value, frames, null, null, null)), sent);
        assertEquals(List.of(0, 2), List.of(pixelParts(sent, "video_url"), pixelParts(sent, "image_url")));
    }

    @Test
    void aWholeClipWhoseFramesCannotBeSampledReachesAModelWithVisionButNoVideoAsItsSummary() throws Exception {
        assumeTrue(FfmpegProbe.isAvailable(), "ffmpeg required");
        var agent = agent("gemini-pro");
        var att = summarized(videoAttachmentWithFile(agent, "web", 4));
        var request = assembled(att, agent);
        assertEquals(1, pixelParts(request, "video_url"), "the fixture sends the whole clip");
        Files.delete(AgentService.workspaceRoot().resolve(att.storagePath));

        assertEquals(withQuestion(request, ChatMessage.user(asked() + "\n\n" + SUMMARY)),
                VisionAudioAssembler.forModel(request, VISION_ONLY));
    }

    @Test
    void aWholeClipReachesAModelWithVisionButNoVideoAsTheDedicatedModelsInterpretationOnceWhenOneIsSet()
            throws Exception {
        assumeTrue(FfmpegProbe.isAvailable(), "ffmpeg required");
        interpreting(server -> {
            var agent = agent("gemini-pro");
            var request = assembled(videoAttachmentWithFile(agent, "web", 4), agent);
            assertEquals(1, pixelParts(request, "video_url"), "the fixture sends the whole clip");
            var expected = withQuestion(request, ChatMessage.user(asked() + "\n\n" + INTERPRETED));

            assertEquals(expected, VisionAudioAssembler.forModel(request, VISION_ONLY));
            assertEquals(expected, VisionAudioAssembler.forModel(request, VISION_ONLY));
            assertEquals(1, server.getRequestCount(), "the second failover reuses the first one's interpretation");
        });
    }

    @Test
    void framesSentToAModelWithVisionAreLeftAsTheyAreForAModelWithVisionButNoVideo() throws Exception {
        assumeTrue(FfmpegProbe.isAvailable(), "ffmpeg required");
        var agent = agent("vis");
        var request = assembled(videoAttachmentWithFile(agent, "web", 4), agent);
        assertEquals(2, pixelParts(request, "image_url"), "the fixture sends the frames");

        assertSame(request, VisionAudioAssembler.forModel(request, VISION_ONLY));
    }

    @Test
    void aWholeClipIsLeftAsItIsForAModelWithVideo() throws Exception {
        assumeTrue(FfmpegProbe.isAvailable(), "ffmpeg required");
        var agent = agent("gemini-pro");
        var request = assembled(videoAttachmentWithFile(agent, "web", 4), agent);
        assertEquals(1, pixelParts(request, "video_url"), "the fixture sends the whole clip");

        assertSame(request, VisionAudioAssembler.forModel(request, model(true, false, true)));
    }

    @Test
    void aWholeClipWhoseRowIsGoneLeavesAModelWithVisionButNoVideoAVideoNoteAfterThePicture() throws Exception {
        assumeTrue(FfmpegProbe.isAvailable(), "ffmpeg required");
        var agent = agent("gemini-pro");
        var video = videoAttachmentWithFile(agent, "web", 4);
        var image = imageBeside(video);
        var request = assembled(video, agent);
        assertEquals(1, pixelParts(request, "video_url"), "the fixture sends the whole clip after the picture");
        deleteRows(video.message);

        assertEquals(withQuestion(request, userParts(
                        Map.of("type", "text", "text", asked() + pathNote(image)),
                        Map.of("type", "image_url", "image_url", Map.of("url", "data:image/png;base64,AQID")),
                        Map.of("type", "text", "text", VIDEO_UNAVAILABLE))),
                VisionAudioAssembler.forModel(request, VISION_ONLY));
    }

    // --- a model reshaped for once, reshaped again for a model that takes less, such as a promoted model's fallback ---

    @Test
    void aWholeClipAModelWithVisionButNoVideoGotAsFramesReachesAModelWithoutVisionAsItsSummary() throws Exception {
        assumeTrue(FfmpegProbe.isAvailable(), "ffmpeg required");
        var agent = agent("gemini-pro");
        var request = assembled(summarized(videoAttachmentWithFile(agent, "web", 4)), agent);
        assertEquals(1, pixelParts(request, "video_url"), "the fixture sends the whole clip");
        var promoted = VisionAudioAssembler.forModel(request, VISION_ONLY);
        assertEquals(2, pixelParts(promoted, "image_url"), "the model with vision but no video gets the frames");

        assertEquals(withQuestion(request, ChatMessage.user(asked() + "\n\n" + SUMMARY)),
                VisionAudioAssembler.forModel(promoted, TEXT_ONLY));
    }

    @Test
    void aWholeClipTheDedicatedModelInterpretedForAModelWithVisionButNoVideoIsThatTextForAModelWithoutVision()
            throws Exception {
        assumeTrue(FfmpegProbe.isAvailable(), "ffmpeg required");
        interpreting(server -> {
            var agent = agent("gemini-pro");
            var request = assembled(videoAttachmentWithFile(agent, "web", 4), agent);
            assertEquals(1, pixelParts(request, "video_url"), "the fixture sends the whole clip");
            var promoted = VisionAudioAssembler.forModel(request, VISION_ONLY);

            assertEquals(withQuestion(request, ChatMessage.user(asked() + "\n\n" + INTERPRETED)),
                    VisionAudioAssembler.forModel(promoted, TEXT_ONLY));
            assertEquals(1, server.getRequestCount(), "the clip is interpreted once");
        });
    }

    @Test
    void aWholeClipWhoseRowIsGoneLeavesAModelWithoutVisionAfterOneWithVisionButNoVideoTheImageNoteAndTheVideoNote()
            throws Exception {
        assumeTrue(FfmpegProbe.isAvailable(), "ffmpeg required");
        var agent = agent("gemini-pro");
        var video = videoAttachmentWithFile(agent, "web", 4);
        var image = imageBeside(video);
        var request = assembled(video, agent);
        assertEquals(1, pixelParts(request, "video_url"), "the fixture sends the whole clip after the picture");
        deleteRows(video.message);
        var promoted = VisionAudioAssembler.forModel(request, VISION_ONLY);
        assertEquals(1, pixelParts(promoted, "image_url"), "the model with vision keeps the picture");

        assertEquals(withQuestion(request, userParts(
                        Map.of("type", "text", "text", asked() + pathNote(image)),
                        Map.of("type", "text", "text", IMAGE_UNAVAILABLE),
                        Map.of("type", "text", "text", VIDEO_UNAVAILABLE))),
                VisionAudioAssembler.forModel(promoted, TEXT_ONLY));
    }

    @Test
    void aVideoAsFramesRejectsAnAttachmentThatIsNoVideo() {
        var agent = agent("vis");
        var att = imageAttachment(agent);

        var refused = assertThrows(VideoAdapterException.class,
                () -> VideoUnderstandingDispatcher.dispatchAsFrames(att));

        assertEquals("not a video attachment", refused.getMessage());
    }

    @Test
    void aVideoAsTextIsTheStoredSummaryWhenNoDedicatedModelIsSet() throws Exception {
        assumeTrue(FfmpegProbe.isAvailable(), "ffmpeg required");
        var agent = agent("vis");
        var att = summarized(videoAttachmentWithFile(agent, "web", 4));

        assertEquals(List.of(Map.of("type", "text", "text", SUMMARY)),
                VideoUnderstandingDispatcher.dispatchAsText(att));
    }

    // --- a dedicated model's description kept on the attachment (JF-1041) ---

    @Test
    void aDescriptionIsStoredWithItsModelAndTheNextTurnReusesItWithoutAskingTheModel() throws Exception {
        assumeTrue(FfmpegProbe.isAvailable(), "ffmpeg required");
        interpreting(server -> {
            var agent = agent("txt");
            var att = videoAttachmentWithFile(agent, "web", 4);

            var first = VideoUnderstandingDispatcher.dispatchAsText(att);
            assertEquals(List.of(WATERFALL, DESCRIBER), stored(att));
            var next = VideoUnderstandingDispatcher.dispatchAsText(reloaded(att));

            assertEquals(List.of(Map.of("type", "text", "text", INTERPRETED)), first);
            assertEquals(first, next);
            assertEquals(1, server.getRequestCount(), "the next turn reused the stored description");
        });
    }

    @Test
    void aDescriptionStoredByTheConfiguredModelIsSentWithoutAskingIt() throws Exception {
        assumeTrue(FfmpegProbe.isAvailable(), "ffmpeg required");
        interpreting(server -> {
            var agent = agent("vis");
            var att = described(videoAttachmentWithFile(agent, "web", 4), "A heron lands on a rock.", DESCRIBER);

            assertEquals(List.of(Map.of("type", "text", "text", DESCRIBED + "A heron lands on a rock.")),
                    VideoUnderstandingDispatcher.dispatch(att, listed(agent), agent));
            assertEquals(0, server.getRequestCount());
        });
    }

    @Test
    void aDescriptionStoredByAnotherModelIsReplacedByTheConfiguredModelsOwn() throws Exception {
        assumeTrue(FfmpegProbe.isAvailable(), "ffmpeg required");
        interpreting(server -> {
            var agent = agent("txt");
            var att = described(videoAttachmentWithFile(agent, "web", 4), "A heron lands on a rock.",
                    "openrouter/qwen/qwen2.5-vl-72b-instruct");

            assertEquals(List.of(Map.of("type", "text", "text", INTERPRETED)),
                    VideoUnderstandingDispatcher.dispatch(att, listed(agent), agent));
            assertEquals(1, server.getRequestCount());
            assertEquals(List.of(WATERFALL, DESCRIBER), stored(att));
        });
    }

    @Test
    void aDescriptionStoredByTheSameModelOnAnotherProviderIsReplaced() throws Exception {
        assumeTrue(FfmpegProbe.isAvailable(), "ffmpeg required");
        interpreting(server -> {
            var agent = agent("txt");
            var att = described(videoAttachmentWithFile(agent, "web", 4), "A heron lands on a rock.",
                    "vllm/google/gemini-2.5-flash");

            assertEquals(List.of(Map.of("type", "text", "text", INTERPRETED)),
                    VideoUnderstandingDispatcher.dispatchAsText(att));
            assertEquals(1, server.getRequestCount());
            assertEquals(List.of(WATERFALL, DESCRIBER), stored(att));
        });
    }

    @Test
    void aDedicatedModelThatReturnsNoTextStoresNothingAndIsAskedAgainNextTurn() throws Exception {
        assumeTrue(FfmpegProbe.isAvailable(), "ffmpeg required");
        interpreting(List.of("", WATERFALL), server -> {
            var agent = agent("txt");
            var att = summarized(videoAttachmentWithFile(agent, "web", 4));

            assertEquals(List.of(Map.of("type", "text", "text", SUMMARY)),
                    VideoUnderstandingDispatcher.dispatchAsText(att), "the stored summary, as before");
            assertEquals(Arrays.asList(null, null), stored(att));
            assertEquals(List.of(Map.of("type", "text", "text", INTERPRETED)),
                    VideoUnderstandingDispatcher.dispatchAsText(reloaded(att)));
            assertEquals(2, server.getRequestCount());
            assertEquals(List.of(WATERFALL, DESCRIBER), stored(att));
        });
    }

    @Test
    void aStoredDescriptionIsNotReusedOnceTheDedicatedModelIsUnset() throws Exception {
        assumeTrue(FfmpegProbe.isAvailable(), "ffmpeg required");
        var agent = agent("txt");
        var att = summarized(described(videoAttachmentWithFile(agent, "web", 4), "A heron lands on a rock.", DESCRIBER));

        assertEquals(List.of(Map.of("type", "text", "text", SUMMARY)), VideoUnderstandingDispatcher.dispatchAsText(att));
    }

    @Test
    void aVideoAsTextRejectsAnAttachmentThatIsNoVideo() {
        var agent = agent("vis");
        var att = imageAttachment(agent);
        assertThrows(VideoAdapterException.class, () -> VideoUnderstandingDispatcher.dispatchAsText(att));
    }

    // --- an agent's video and video interpretation switches (JF-1160) ---

    private static final String VIDEO_NOT_VIEWED = "[Video: you cannot view videos, so you cannot know what it shows; "
            + "tell the sender you cannot view videos rather than asking for it again]";

    @Test
    void anAgentWithVideoOffSendsAModelWithVideoItsClipAsTheFramesAModelWithoutVideoGets() throws Exception {
        assumeTrue(FfmpegProbe.isAvailable(), "ffmpeg required");
        var agent = switched(agent("gemini-pro"), true, false, true);

        var request = assembledAs(videoAttachmentWithFile(agent, "web", 4), agent);

        assertEquals(List.of(0, 2), List.of(pixelParts(request, "video_url"), pixelParts(request, "image_url")));
    }

    @Test
    void anAgentWithVisionOffGetsAVideoAsItsFrameSummaryNotItsFrames() throws Exception {
        assumeTrue(FfmpegProbe.isAvailable(), "ffmpeg required");
        var agent = switched(agent("vis"), false, true, true);

        var request = assembledAs(summarized(videoAttachmentWithFile(agent, "web", 4)), agent);

        assertEquals(withQuestion(request, ChatMessage.user(asked() + "\n\n" + SUMMARY)), request);
    }

    @Test
    void anAgentWithVisionOffGetsAClipTooLargeToSendWholeAsItsFrameSummaryNotItsFrames() throws Exception {
        assumeTrue(FfmpegProbe.isAvailable(), "ffmpeg required");
        var agent = switched(agent("gemini-pro"), false, true, true);
        var att = summarized(oversized(videoAttachmentWithFile(agent, "web", 4)));

        var request = overCap(() -> assembledAs(att, agent));

        assertEquals(withQuestion(request, ChatMessage.user(asked() + "\n\n" + SUMMARY)), request);
    }

    @Test
    void withInterpretationOffAVideoReachesAModelWithVisionAsANoteAndNeverGoesToTheVideoModel() throws Exception {
        assumeTrue(FfmpegProbe.isAvailable(), "ffmpeg required");
        interpreting(server -> {
            var agent = switched(agent("vis"), true, true, false);

            var request = assembledAs(videoAttachmentWithFile(agent, "web", 4), agent);

            assertEquals(withQuestion(request, ChatMessage.user(asked() + "\n\n" + VIDEO_NOT_VIEWED)), request);
            assertEquals(0, server.getRequestCount());
        });
    }

    @Test
    void withInterpretationOffADescriptionAndSummaryStoredOnACopiedVideoAreNotSent() throws Exception {
        assumeTrue(FfmpegProbe.isAvailable(), "ffmpeg required");
        interpreting(server -> {
            var agent = switched(agent("txt"), true, true, false);
            var copied = summarized(described(videoAttachmentWithFile(agent, "web", 4), WATERFALL, DESCRIBER));

            var request = assembledAs(copied, agent);

            assertEquals(withQuestion(request, ChatMessage.user(asked() + "\n\n" + VIDEO_NOT_VIEWED)), request);
            assertEquals(0, server.getRequestCount());
        });
    }

    @Test
    void withInterpretationOffAModelWithVideoStillGetsTheWholeClip() throws Exception {
        assumeTrue(FfmpegProbe.isAvailable(), "ffmpeg required");
        var agent = switched(agent("gemini-pro"), true, true, false);

        var request = assembledAs(videoAttachmentWithFile(agent, "web", 4), agent);

        assertEquals(List.of(1, 0), List.of(pixelParts(request, "video_url"), pixelParts(request, "image_url")));
    }

    @Test
    void withInterpretationOffAClipTooLargeToSendWholeReachesAModelWithVideoAsUnavailable() throws Exception {
        assumeTrue(FfmpegProbe.isAvailable(), "ffmpeg required");
        var agent = switched(agent("gemini-pro"), true, true, false);
        var att = summarized(oversized(videoAttachmentWithFile(agent, "web", 4)));

        var request = overCap(() -> assembledAs(att, agent));

        assertEquals(withQuestion(request, ChatMessage.user(asked() + "\n\n" + VIDEO_UNAVAILABLE)), request);
    }

    @Test
    void withNothingSetToInterpretVideoAnAgentWithNeitherVideoNorVisionIsToldItCannotViewVideos() throws Exception {
        assumeTrue(FfmpegProbe.isAvailable(), "ffmpeg required");
        var agent = agent("txt");

        var request = assembledAs(videoAttachmentWithFile(agent, "web", 4), agent);

        assertEquals(withQuestion(request, ChatMessage.user(asked() + "\n\n" + VIDEO_NOT_VIEWED)), request);
    }

    @Test
    void withInterpretationOffAWholeClipReachesAFallbackWithoutVideoAsANoteAndNeverGoesToTheVideoModel()
            throws Exception {
        assumeTrue(FfmpegProbe.isAvailable(), "ffmpeg required");
        interpreting(server -> {
            var agent = switched(agent("gemini-pro"), true, true, false);
            var request = assembledAs(videoAttachmentWithFile(agent, "web", 4), agent);
            assertEquals(1, pixelParts(request, "video_url"), "the fixture sends the whole clip");

            assertEquals(withQuestion(request, ChatMessage.user(asked() + "\n\n" + VIDEO_UNAVAILABLE)),
                    VisionAudioAssembler.forModel(request, VISION_ONLY, MediaAccess.of(agent)));
            assertEquals(0, server.getRequestCount());
        });
    }

    @Test
    void aWholeClipWhoseRowIsGoneTellsAnAgentThatCannotViewVideosSo() throws Exception {
        assumeTrue(FfmpegProbe.isAvailable(), "ffmpeg required");
        var agent = agent("gemini-pro");
        var video = videoAttachmentWithFile(agent, "web", 4);
        var request = assembled(video, agent);
        assertEquals(1, pixelParts(request, "video_url"), "the fixture sends the whole clip");
        deleteRows(video.message);
        var cannotView = new MediaAccess(new MediaSwitches(true, true, true, true, false, false), true, true, false);

        assertEquals(withQuestion(request, userParts(Map.of("type", "text", "text", asked()),
                        Map.of("type", "text", "text", VIDEO_NOT_VIEWED))),
                VisionAudioAssembler.forModel(request, VISION_ONLY, cannotView));
    }

    @Test
    void anAgentWithCaptionsOffStillGetsAVideoAsASummaryTheCaptionModelMadeOfItsFrames() throws Exception {
        assumeTrue(FfmpegProbe.isAvailable(), "ffmpeg required");
        captioning(server -> {
            var agent = agent("txt");
            agent.captionsEnabled = false;
            agent.save();
            var att = videoAttachmentWithFile(agent, "web", 4);

            var request = assembledAs(att, agent);

            assertEquals(withQuestion(request, ChatMessage.user(asked() + "\n\n" + reloaded(att).videoSummary)),
                    request);
            assertEquals(CAPTIONED_SUMMARY, reloaded(att).videoSummary);
            assertEquals(3, server.getRequestCount(), "two frames captioned, then the overview");
        });
    }

    @Test
    void withInterpretationOffAVideoIsNeverSentToTheCaptionModel() throws Exception {
        assumeTrue(FfmpegProbe.isAvailable(), "ffmpeg required");
        captioning(server -> {
            var agent = switched(agent("txt"), true, true, false);
            var att = videoAttachmentWithFile(agent, "web", 4);

            var request = assembledAs(att, agent);

            assertEquals(withQuestion(request, ChatMessage.user(asked() + "\n\n" + VIDEO_NOT_VIEWED)), request);
            assertEquals(0, server.getRequestCount());
            assertNull(reloaded(att).videoSummary);
        });
    }

    /** A 4-second clip's summary as {@link #captioning} has the caption model and the agent's model answer. */
    private static final String CAPTIONED_SUMMARY = """
            Video summary (duration 00:00:04, 2 frames sampled):
            [00:00:01] A test pattern
            [00:00:03] A test pattern

            Overview: A test pattern""";

    /** {@code agent} with these switches, saved. */
    private static Agent switched(Agent agent, boolean vision, boolean video, boolean interpretation) {
        agent.visionEnabled = vision;
        agent.videoEnabled = video;
        agent.videoInterpretationEnabled = interpretation;
        agent.save();
        return agent;
    }

    /** {@link #assembled} for {@code agent}'s model as its switches leave it, as a turn resolves it. */
    private static List<ChatMessage> assembledAs(MessageAttachment att, Agent agent) {
        var hydration = MessageHydrator.buildMessages("sys", att.message.conversation);
        assertEquals(1, hydration.videoBearers().size(), "test precondition: the video's turn is a bearer");
        return VisionAudioAssembler.applyVideoForCapability(hydration.messages(), hydration.videoBearers(), agent,
                ModelResolver.modelInfo(agent, ProviderRegistry.get(agent.modelProvider), agent.modelId), MediaAccess.of(agent));
    }

    /** {@code att} marked as larger than the 1 MiB inline cap {@link #overCap} sets; its file stays small to sample. */
    private static MessageAttachment oversized(MessageAttachment att) {
        return sized(att, 2 * CAP_BYTES);
    }

    private static MessageAttachment sized(MessageAttachment att, long bytes) {
        att.sizeBytes = bytes;
        att.save();
        return att;
    }

    /** The inline cap {@link #overCap} sets. */
    private static final long CAP_BYTES = 1024 * 1024;

    private static <T> T overCap(Supplier<T> body) {
        ConfigService.set("video.maxInlineMb", "1");
        ConfigService.clearCache();
        try {
            return body.get();
        } finally {
            ConfigService.set("video.maxInlineMb", "");
            ConfigService.clearCache();
        }
    }

    /**
     * {@code body} with a caption model set, on a server that also stands in for the test provider, answering each
     * request with "A test pattern".
     */
    private static void captioning(WithServer body) throws Exception {
        try (var server = new MockWebServer()) {
            server.start();
            ConfigService.set("provider.openrouter.baseUrl", server.url("/").toString());
            ConfigService.set("provider.openrouter.apiKey", "sk-test");
            ConfigService.set("provider.test.baseUrl", server.url("/").toString());
            ConfigService.set("caption.provider", "openrouter");
            ConfigService.set("caption.model", "google/gemini-2.5-flash");
            ConfigService.clearCache();
            ProviderRegistry.refresh();
            for (int i = 0; i < 4; i++) {
                server.enqueue(new MockResponse.Builder().code(200)
                        .addHeader("Content-Type", "application/json")
                        .body(new Buffer().writeUtf8("{\"choices\":[{\"index\":0,\"finish_reason\":\"stop\","
                                + "\"message\":{\"role\":\"assistant\",\"content\":\"A test pattern\"}}]}"))
                        .build());
            }
            body.run(server);
        } finally {
            ConfigService.set("caption.provider", "");
            ConfigService.set("caption.model", "");
            ConfigService.set("provider.test.baseUrl", "http://127.0.0.1:1");
            ConfigService.clearCache();
            ProviderRegistry.refresh();
        }
    }

    /** The request built for {@code att}'s conversation, its video spliced in as {@code agent}'s model takes it. */
    private static List<ChatMessage> assembled(MessageAttachment att, Agent agent) {
        var hydration = MessageHydrator.buildMessages("sys", att.message.conversation);
        assertEquals(1, hydration.videoBearers().size(), "test precondition: the video's turn is a bearer");
        return VisionAudioAssembler.applyVideoForCapability(hydration.messages(), hydration.videoBearers(), agent,
                listed(agent), MediaAccess.of(agent));
    }

    /** {@code agent}'s own model as the test provider lists it. */
    private static ModelInfo listed(Agent agent) {
        return ProviderRegistry.get(agent.modelProvider).config().models().stream()
                .filter(m -> m.id().equals(agent.modelId)).findFirst().orElseThrow();
    }

    /** {@code request} with its one user message replaced by {@code question}. */
    private static List<ChatMessage> withQuestion(List<ChatMessage> request, ChatMessage question) {
        var expected = new ArrayList<>(request);
        for (int i = 0; i < expected.size(); i++) {
            if (MessageRole.USER.value.equals(expected.get(i).role())) expected.set(i, question);
        }
        return expected;
    }

    private static int pixelParts(List<ChatMessage> request, String type) {
        var count = 0;
        for (var message : request) {
            if (!(message.content() instanceof List<?> parts)) continue;
            for (var part : parts) {
                if (part instanceof Map<?, ?> map && type.equals(map.get("type"))) count++;
            }
        }
        return count;
    }

    private static MessageAttachment described(MessageAttachment att, String description, String model) {
        att.videoInterpretation = description;
        att.videoInterpretationModel = model;
        att.save();
        return att;
    }

    /** {@code att}'s stored description and the model that wrote it, as the database holds them. */
    private static List<String> stored(MessageAttachment att) {
        var row = JPA.em().createQuery("SELECT a.videoInterpretation, a.videoInterpretationModel FROM MessageAttachment a"
                + " WHERE a.id = :id", Object[].class).setParameter("id", att.id).getSingleResult();
        return Arrays.asList((String) row[0], (String) row[1]);
    }

    /** {@code att} as a later turn loads it, from the database. */
    private static MessageAttachment reloaded(MessageAttachment att) {
        JPA.em().flush();
        JPA.em().clear();
        return MessageAttachment.findById(att.id);
    }

    private static MessageAttachment summarized(MessageAttachment att) {
        att.videoSummary = SUMMARY;
        att.save();
        return att;
    }

    private static final String DESCRIBED = """
            [Video description (auto-generated): you cannot watch video directly, so a vision model analyzed the \
            video the user attached and produced the description below. Treat it as your own observation of the video \
            and answer the user from it — do not tell the user you cannot see or process videos.]

            """;
    private static final String WATERFALL = "A waterfall cascades into a green pool.";
    private static final String INTERPRETED = DESCRIBED + WATERFALL;
    /** The dedicated model {@link #interpreting} sets, as a stored description records it. */
    private static final String DESCRIBER = "openrouter/google/gemini-2.5-flash";
    private static final String IMAGE_UNAVAILABLE =
            "[Image: auto-description unavailable — you cannot read the image contents directly]";
    private static final String VIDEO_UNAVAILABLE =
            "[Video: description unavailable — you cannot watch the video directly]";
    private static final String CAPTION = "A red bicycle leaning on a brick wall";
    private static final ModelInfo TEXT_ONLY = model(false, false, false);
    private static final ModelInfo VISION_ONLY = model(true, false, false);

    /** A listed model that takes these media. */
    private static ModelInfo model(boolean vision, boolean audio, boolean video) {
        return new ModelInfo("m", "M", 100000, 4096, false, vision, audio, video, true, -1, -1, -1, -1, null, false);
    }

    private interface WithServer {
        void run(MockWebServer server) throws Exception;
    }

    /** {@code body} with a dedicated video model set, on a server answering each request with {@link #WATERFALL}. */
    private static void interpreting(WithServer body) throws Exception {
        interpreting(List.of(WATERFALL, WATERFALL, WATERFALL), body);
    }

    /** {@code body} with a dedicated video model set, on a server answering its requests with {@code replies} in turn. */
    private static void interpreting(List<String> replies, WithServer body) throws Exception {
        try (var server = new MockWebServer()) {
            server.start();
            ConfigService.set("provider.openrouter.baseUrl", server.url("/").toString());
            ConfigService.set("provider.openrouter.apiKey", "sk-test");
            ConfigService.set("video.provider", "openrouter");
            ConfigService.set("video.model", "google/gemini-2.5-flash");
            ConfigService.clearCache();
            for (var reply : replies) {
                server.enqueue(new MockResponse.Builder().code(200)
                        .addHeader("Content-Type", "application/json")
                        .body(new Buffer().writeUtf8("{\"choices\":[{\"message\":{\"role\":\"assistant\","
                                + "\"content\":\"" + reply + "\"}}]}"))
                        .build());
            }
            body.run(server);
        } finally {
            ConfigService.set("video.provider", "");
            ConfigService.set("video.model", "");
            ConfigService.clearCache();
        }
    }

    /** A captioned picture, with its file, attached to {@code video}'s message after the video. */
    private static MessageAttachment imageBeside(MessageAttachment video) throws Exception {
        var conv = video.message.conversation;
        var att = new MessageAttachment();
        att.message = video.message;
        att.uuid = UUID.randomUUID().toString();
        var relative = "attachments/" + conv.id + "/" + att.uuid + ".png";
        Files.write(AgentService.acquireWorkspacePath(conv.agent.name, relative), new byte[] {1, 2, 3});
        att.originalFilename = "photo.png";
        att.storagePath = conv.agent.name + "/" + relative;
        att.mimeType = "image/png";
        att.sizeBytes = 3L;
        att.kind = MessageAttachment.KIND_IMAGE;
        att.caption = CAPTION;
        att.save();
        return att;
    }

    /** What the model is told of the clip {@link #videoAttachmentWithFile} made, whatever form it is sent in. */
    private String clipNote = "";

    /** The question as the model is sent it, with the clip's path. */
    private String asked() {
        return QUESTION + clipNote;
    }

    private static String pathNote(MessageAttachment image) {
        return "\n[The image above is in your workspace at \"" + AttachmentService.workspaceRelativePath(image)
                + "\" — use that path with the printer, documents or filesystem tools]";
    }

    private static String captionBlock(MessageAttachment image) {
        return "\n\n[Image description: " + CAPTION + " (auto-generated — you cannot read the image contents directly, "
                + "so treat this description as your own observation of the image and answer from it; do not tell the "
                + "user you cannot see images. The file is in your workspace at \""
                + AttachmentService.workspaceRelativePath(image) + "\", which you can move/copy/send with the documents "
                + "or filesystem tools)]";
    }

    private static void deleteRows(Message message) {
        MessageAttachment.delete("message.id = ?1", message.id);
        Message.delete("id = ?1", message.id);
        JPA.em().clear();
    }

    @SafeVarargs
    private static ChatMessage userParts(Map<String, ?>... parts) {
        return new ChatMessage(MessageRole.USER.value, List.of(parts), null, null, null);
    }

    // --- helpers ---

    private Agent agent(String modelId) {
        var agent = new Agent();
        agent.name = "video-agent-" + UUID.randomUUID().toString().substring(0, 8);
        agent.modelProvider = "test";
        agent.modelId = modelId;
        agent.save();
        return agent;
    }

    private Conversation newConversation(Agent agent, String channel) {
        var conv = new Conversation();
        conv.agent = agent;
        conv.channelType = channel;
        conv.peerId = "tester";
        conv.save();
        return conv;
    }

    private Message newMessage(Conversation conv) {
        var msg = new Message();
        msg.conversation = conv;
        msg.role = MessageRole.USER.value;
        msg.content = "what happens in this video?";
        msg.save();
        return msg;
    }

    private MessageAttachment imageAttachment(Agent agent) {
        var conv = newConversation(agent, "web");
        var att = new MessageAttachment();
        att.message = newMessage(conv);
        att.uuid = UUID.randomUUID().toString();
        att.originalFilename = "photo.png";
        att.storagePath = agent.name + "/attachments/" + conv.id + "/" + att.uuid + ".png";
        att.mimeType = "image/png";
        att.sizeBytes = 1L;
        att.kind = MessageAttachment.KIND_IMAGE;
        att.save();
        return att;
    }

    private MessageAttachment videoAttachmentWithFile(Agent agent, String channel, int seconds) throws Exception {
        var conv = newConversation(agent, channel);
        var uuid = UUID.randomUUID().toString();
        var dir = AgentService.acquireWorkspacePath(agent.name, "attachments/" + conv.id);
        Files.createDirectories(dir);
        var videoPath = dir.resolve(uuid + ".mp4");
        generateTestVideo(videoPath, seconds);
        var att = new MessageAttachment();
        att.message = newMessage(conv);
        att.uuid = uuid;
        att.originalFilename = "clip.mp4";
        att.storagePath = agent.name + "/attachments/" + conv.id + "/" + uuid + ".mp4";
        clipNote = "\n[The video sent here is in your workspace at \"attachments/" + conv.id + "/" + uuid + ".mp4\" — use "
                + "that path with the documents or filesystem tools]";
        att.mimeType = "video/mp4";
        att.sizeBytes = Files.size(videoPath);
        att.kind = MessageAttachment.KIND_VIDEO;
        att.save();
        return att;
    }

    private void generateTestVideo(Path out, int seconds) throws Exception {
        var pb = new ProcessBuilder("ffmpeg", "-hide_banner", "-loglevel", "error", "-y", "-f", "lavfi",
                "-i", "testsrc=duration=" + seconds + ":size=128x128:rate=5", "-pix_fmt", "yuv420p", out.toString());
        pb.redirectErrorStream(true);
        var proc = pb.start();
        try (var s = proc.getInputStream()) { s.readAllBytes(); }
        assertTrue(proc.waitFor(Duration.ofSeconds(60)), "ffmpeg testsrc generation finished");
        assertEquals(0, proc.exitValue(), "ffmpeg testsrc generation succeeded");
    }
}
