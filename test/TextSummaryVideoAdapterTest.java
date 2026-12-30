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
import play.test.Fixtures;
import services.AgentService;
import services.ConfigService;
import services.transcription.FfmpegProbe;
import services.video.TextSummaryVideoAdapter;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * JCLAW-222: text-summary adapter. Cache reuse + the frame-count cap are pure/DB unit
 * tests; the happy path samples a real generated clip and mocks the caption + overview
 * HTTP (one MockWebServer serves both, since both are OpenAI-compatible
 * /chat/completions calls).
 */
class TextSummaryVideoAdapterTest extends TransactionalUnitTest {

    private MockWebServer server;

    @BeforeEach
    void setUp() {
        Fixtures.deleteDatabase();
        ConfigService.clearCache();
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.close();
            server = null;
        }
        ConfigService.clearCache();
    }

    // --- cache reuse: a persisted summary short-circuits before any sampling/captioning ---

    @Test
    void reusesPersistedSummary() {
        var att = persistVideoAttachment("Video summary (duration 00:00:10, 1 frames sampled):\n[00:00:05] a cat");
        // No ffmpeg, no caption provider configured: a cache MISS here would throw, so reaching
        // the cached value proves the short-circuit.
        var parts = TextSummaryVideoAdapter.contentParts(att, null);
        assertEquals(1, parts.size());
        assertEquals("text", parts.getFirst().get("type"));
        assertTrue(((String) parts.getFirst().get("text")).contains("[00:00:05] a cat"));
    }

    // --- happy path: real frames + mocked caption/overview → persisted [hh:mm:ss] timeline ---

    @Test
    void buildsAndPersistsTimelineSummary() throws Exception {
        assumeTrue(FfmpegProbe.isAvailable(), "ffmpeg required for the text-summary happy path");

        server = new MockWebServer();
        server.start();
        IntStream.range(0, 16).forEach(_ -> {
            server.enqueue(new MockResponse.Builder().code(200)
                    .addHeader("Content-Type", "application/json")
                    .body(jsonBuf("{\"choices\":[{\"index\":0,\"finish_reason\":\"stop\","
                            + "\"message\":{\"role\":\"assistant\",\"content\":\"a frame caption\"}}]}"))
                    .build());
        });
        ConfigService.set("provider.video-summary-compat.baseUrl", server.url("/").toString());
        ConfigService.set("provider.video-summary-compat.apiKey", "test-key");
        ConfigService.set("provider.openrouter.baseUrl", server.url("/").toString());
        ConfigService.set("provider.openrouter.apiKey", "test-key");
        ConfigService.set("caption.provider", "openrouter");
        ConfigService.set("caption.model", "google/gemini-2.5-flash");
        ConfigService.clearCache();
        ProviderRegistry.refresh();

        var agent = newAgent("video-summary-compat", "gpt-4o-mini");
        var att = persistVideoAttachmentWithFile(agent, 40);

        var parts = TextSummaryVideoAdapter.contentParts(att, agent);
        var text = (String) parts.getFirst().get("text");

        // 40 s at default 10 s/frame → 4 frames (≤ the cap, 8); timestamps 5/15/25/35 s.
        assertTrue(text.contains("4 frames sampled"), "header states frame count: " + text);
        assertTrue(text.contains("[00:00:05] a frame caption"), "timeline line present: " + text);
        assertTrue(text.contains("Overview: a frame caption"), "overview present: " + text);

        var reloaded = (MessageAttachment) MessageAttachment.findById(att.id);
        assertNotNull(reloaded.videoSummary, "summary persisted for reuse");
        assertTrue(reloaded.videoSummary.contains("4 frames sampled"));
    }

    @Test
    void aSummaryNoFrameCouldBeCaptionedForIsNotStoredSoTheNextTurnBuildsItAgain() throws Exception {
        assumeTrue(FfmpegProbe.isAvailable(), "ffmpeg required to sample frames");
        startCaptionServer();
        IntStream.range(0, 4).forEach(_ -> server.enqueue(noText()));
        var agent = newAgent("video-summary-compat", "gpt-4o-mini");
        var att = persistVideoAttachmentWithFile(agent, 40);

        var first = (String) TextSummaryVideoAdapter.contentParts(att, agent).getFirst().get("text");

        assertEquals(List.of("[00:00:05] (frame caption unavailable)", "[00:00:15] (frame caption unavailable)",
                "[00:00:25] (frame caption unavailable)", "[00:00:35] (frame caption unavailable)"), timeline(first));
        assertNull(((MessageAttachment) MessageAttachment.findById(att.id)).videoSummary);

        // Four frames, then the overview.
        IntStream.range(0, 5).forEach(_ -> server.enqueue(captioned("a frame caption")));
        var second = (String) TextSummaryVideoAdapter.contentParts(att, agent).getFirst().get("text");

        assertEquals(List.of("[00:00:05] a frame caption", "[00:00:15] a frame caption",
                "[00:00:25] a frame caption", "[00:00:35] a frame caption"), timeline(second));
        assertEquals(second, ((MessageAttachment) MessageAttachment.findById(att.id)).videoSummary);
    }

    @Test
    void aSummaryWithOneCaptionedFrameIsStored() throws Exception {
        assumeTrue(FfmpegProbe.isAvailable(), "ffmpeg required to sample frames");
        startCaptionServer();
        server.enqueue(captioned("a red ball"));
        IntStream.range(0, 3).forEach(_ -> server.enqueue(noText()));
        server.enqueue(captioned("A red ball is shown."));
        var agent = newAgent("video-summary-compat", "gpt-4o-mini");
        var att = persistVideoAttachmentWithFile(agent, 40);

        var text = (String) TextSummaryVideoAdapter.contentParts(att, agent).getFirst().get("text");

        assertEquals(List.of("[00:00:05] a red ball", "[00:00:15] (frame caption unavailable)",
                "[00:00:25] (frame caption unavailable)", "[00:00:35] (frame caption unavailable)"), timeline(text));
        assertEquals(text, ((MessageAttachment) MessageAttachment.findById(att.id)).videoSummary);
    }

    // --- helpers ---

    private void startCaptionServer() throws Exception {
        server = new MockWebServer();
        server.start();
        ConfigService.set("provider.video-summary-compat.baseUrl", server.url("/").toString());
        ConfigService.set("provider.video-summary-compat.apiKey", "test-key");
        ConfigService.set("provider.openrouter.baseUrl", server.url("/").toString());
        ConfigService.set("provider.openrouter.apiKey", "test-key");
        ConfigService.set("caption.provider", "openrouter");
        ConfigService.set("caption.model", "google/gemini-2.5-flash");
        ConfigService.clearCache();
        ProviderRegistry.refresh();
    }

    private static MockResponse captioned(String text) {
        return new MockResponse.Builder().code(200).addHeader("Content-Type", "application/json")
                .body(jsonBuf("{\"choices\":[{\"index\":0,\"finish_reason\":\"stop\","
                        + "\"message\":{\"role\":\"assistant\",\"content\":\"" + text + "\"}}]}"))
                .build();
    }

    private static MockResponse noText() {
        return new MockResponse.Builder().code(200).addHeader("Content-Type", "application/json")
                .body(jsonBuf("{\"choices\":[{\"index\":0,\"finish_reason\":\"length\","
                        + "\"message\":{\"role\":\"assistant\",\"content\":null}}]}"))
                .build();
    }

    private static List<String> timeline(String summary) {
        return summary.lines().filter(l -> l.startsWith("[")).toList();
    }

    private MessageAttachment persistVideoAttachment(String summary) {
        var agent = newAgent("video-summary-compat", "gpt-4o-mini");
        var att = attachmentFor(agent, UUID.randomUUID().toString());
        att.videoSummary = summary;
        att.save();
        return att;
    }

    private MessageAttachment persistVideoAttachmentWithFile(Agent agent, int seconds) throws Exception {
        var uuid = UUID.randomUUID().toString();
        var conv = newConversation(agent);
        var dir = AgentService.acquireWorkspacePath(agent.name, "attachments/" + conv.id);
        Files.createDirectories(dir);
        var videoPath = dir.resolve(uuid + ".mp4");
        generateTestVideo(videoPath, seconds);
        var att = new MessageAttachment();
        att.message = newMessage(conv);
        att.uuid = uuid;
        att.originalFilename = "clip.mp4";
        att.storagePath = agent.name + "/attachments/" + conv.id + "/" + uuid + ".mp4";
        att.mimeType = "video/mp4";
        att.sizeBytes = Files.size(videoPath);
        att.kind = MessageAttachment.KIND_VIDEO;
        att.save();
        return att;
    }

    private MessageAttachment attachmentFor(Agent agent, String uuid) {
        var conv = newConversation(agent);
        var att = new MessageAttachment();
        att.message = newMessage(conv);
        att.uuid = uuid;
        att.originalFilename = "clip.mp4";
        att.storagePath = agent.name + "/attachments/" + conv.id + "/" + uuid + ".mp4";
        att.mimeType = "video/mp4";
        att.sizeBytes = 1L;
        att.kind = MessageAttachment.KIND_VIDEO;
        return att;
    }

    private Agent newAgent(String provider, String model) {
        var agent = new Agent();
        agent.name = "video-agent-" + UUID.randomUUID().toString().substring(0, 8);
        agent.modelProvider = provider;
        agent.modelId = model;
        agent.save();
        return agent;
    }

    private Conversation newConversation(Agent agent) {
        var conv = new Conversation();
        conv.agent = agent;
        conv.channelType = "web";
        conv.peerId = "tester";
        conv.save();
        return conv;
    }

    private Message newMessage(Conversation conv) {
        var msg = new Message();
        msg.conversation = conv;
        msg.role = MessageRole.USER.value;
        msg.content = "describe this video";
        msg.save();
        return msg;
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

    private static Buffer jsonBuf(String s) {
        var b = new Buffer();
        b.writeUtf8(s);
        return b;
    }
}
