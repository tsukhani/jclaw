import agents.ToolContext;
import agents.VisionAudioAssembler;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpServer;
import models.Agent;
import models.Message;
import models.MessageAttachment;
import okhttp3.OkHttpClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import services.AgentService;
import services.AttachmentService;
import services.ConversationService;
import services.Tx;
import services.UvProbe;
import services.transcription.LlmAudio;
import services.transcription.OpenAiCompatibleTranscriptionClient;
import services.transcription.WhisperLocalTranscriptionService;
import tools.DiarizeAudioTool;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * JCLAW-1476: a file saved before its agent was renamed, read back once a new agent has the old name and a file of its
 * own at the same path. The class holds no transaction, as the threads that transcribe, diarize and sample hold none.
 */
class RenamedAgentAttachmentsTest extends UnitTest {

    private static final byte[] SAVED = "saved before the rename".getBytes(StandardCharsets.UTF_8);
    private static final byte[] THEIRS = "the new agent's own file".getBytes(StandardCharsets.UTF_8);

    private final ScrapeConfigGuard config = new ScrapeConfigGuard();
    private final String suffix = UUID.randomUUID().toString().substring(0, 8);
    private final String oldName = "jclaw1476-alice-" + suffix;
    private final String newName = "jclaw1476-bob-" + suffix;
    private Long agentId;
    private Long messageId;
    private Long newAgentId;

    @BeforeEach
    void setUp() {
        agentId = Tx.run(() -> AgentService.create(oldName, "openrouter", "gpt-4.1").id);
        messageId = Tx.run(() -> ConversationService.appendUserMessage(
                ConversationService.create(Agent.findById(agentId), "web", "jclaw1476"), "Look at this.").id);
    }

    @AfterEach
    void tearDown() {
        config.restore();
        UvProbe.setForTest(null);
        for (var id : new Long[] {agentId, newAgentId}) {
            if (id != null) Tx.run(() -> AgentService.delete(Agent.findById(id)));
        }
    }

    // --- what a turn sends the model ---

    @Test
    void aTurnSendsThePictureAndNamesThePathItHasInTheWorkspace() {
        var picture = savedBeforeTheRename("image/png");

        var sent = Tx.run(() -> VisionAudioAssembler.userMessageFor(Message.findById(messageId), true, true).content());

        assertEquals(List.of(
                Map.of("type", "text", "text", "Look at this.\n[The image above is in your workspace at \""
                        + pathOf(picture) + "\" — use that path with the printer, documents or filesystem tools]"),
                Map.of("type", "image_url", "image_url", Map.of("url", "data:image/png;base64," + base64(SAVED)))), sent);
    }

    @Test
    void aModelThatHearsAudioIsSentTheRecording() throws IOException {
        var recording = savedBeforeTheRename("audio/mpeg");

        assertEquals(new LlmAudio.Prepared(base64(SAVED), "mp3"), LlmAudio.prepare(recording));
    }

    @Test
    void theCloudModelTranscribesTheRecording() throws IOException {
        var recording = savedBeforeTheRename("audio/mpeg");
        var uploads = new CopyOnWriteArrayList<String>();
        var server = answering("/audio/transcriptions", "{\"text\":\"Noon.\"}", uploads);
        try {
            config.set("provider.jclaw1476.baseUrl", addressOf(server));
            config.set("provider.jclaw1476.apiKey", "sk-test");

            assertEquals("Noon.", new OpenAiCompatibleTranscriptionClient("jclaw1476", new OkHttpClient())
                    .transcribe(recording));
        } finally {
            server.stop(0);
        }
        assertEquals(1, uploads.size());
        assertTrue(uploads.getFirst().contains(new String(SAVED, StandardCharsets.UTF_8)), uploads.getFirst());
    }

    @Test
    void theLocalModelTranscribesTheRecording() throws IOException {
        var recording = savedBeforeTheRename("audio/mpeg");
        var asked = new CopyOnWriteArrayList<String>();
        var server = answering("/transcribe", """
                {"segments":[{"startMs":0,"endMs":100,"text":"Noon."}]}""", asked);
        try {
            answer(server, "/health", "{\"model\":\"asr\"}", new CopyOnWriteArrayList<>());
            config.set("transcription.asr.local.port", String.valueOf(server.getAddress().getPort()));
            UvProbe.setForTest(new UvProbe.ProbeResult(true, "the sidecar is this test's server"));

            assertEquals("Noon.", new WhisperLocalTranscriptionService().transcribe(recording));
        } finally {
            server.stop(0);
        }
        assertEquals(List.of(fileOf(newName, recording).toString()), asked.stream()
                .map(body -> JsonParser.parseString(body).getAsJsonObject().get("audio_path").getAsString()).toList());
    }

    @Test
    void theDiarizeToolSendsItsModelTheRecording() throws IOException {
        var recording = savedBeforeTheRename("audio/mpeg");
        var asked = new CopyOnWriteArrayList<String>();
        var server = answering("/chat/completions", """
                {"choices":[{"index":0,"message":{"role":"assistant","content":"Speaker 1: Noon."},
                 "finish_reason":"stop"}],"usage":{"prompt_tokens":10,"completion_tokens":5}}""", asked);
        try {
            config.set("provider.jclaw1476.baseUrl", addressOf(server));
            config.set("provider.jclaw1476.apiKey", "sk-test");
            config.set(DiarizeAudioTool.PROVIDER_KEY, "jclaw1476");
            config.set(DiarizeAudioTool.MODEL_KEY, "hears-audio");

            assertEquals("Diarized transcript of saved (via jclaw1476 hears-audio):\n\nSpeaker 1: Noon.",
                    ToolContext.withConversation(recording.message.conversation.id,
                            () -> new DiarizeAudioTool().execute("{\"attachment_uuid\":\"" + recording.uuid + "\"}", null)));
        } finally {
            server.stop(0);
        }
        assertEquals(1, asked.size());
        assertTrue(asked.getFirst().contains(base64(SAVED)), asked.getFirst());
    }

    // --- what JClaw itself does with the file ---

    @Test
    void aChannelIsSentTheGeneratedFile() throws IOException {
        var generated = savedBeforeTheRename("application/pdf");

        var sent = Tx.run(() -> AttachmentService.resolveGeneratedForSend(generated.uuid));

        assertNotNull(sent, "the file is on disk");
        assertArrayEquals(SAVED, Files.readAllBytes(sent.file().toPath()));
    }

    @Test
    void aVideoThatWasBeingMadeIsWrittenToTheRenamedAgentsWorkspace() throws IOException {
        var placeholder = Tx.run(() -> {
            Message message = Message.findById(messageId);
            return AttachmentService.createGeneratedVideoPlaceholder(message.conversation.agent, message, null, null);
        });
        renamed(placeholder);

        Tx.run(() -> AttachmentService.fillGeneratedVideo(MessageAttachment.findById(placeholder.id), SAVED, "video/mp4"));

        assertArrayEquals(SAVED, Files.readAllBytes(fileOf(newName, placeholder)));
        assertArrayEquals(THEIRS, Files.readAllBytes(fileOf(oldName, placeholder)));
    }

    @Test
    void deletingTheAttachmentDeletesItsFileAndLeavesTheNewAgents() throws IOException {
        var saved = savedBeforeTheRename("image/png");
        assertTrue(Files.exists(fileOf(newName, saved)), "the rename moved the file");

        assertTrue(Tx.run(() -> AttachmentService.markDeleted(MessageAttachment.findById(saved.id))));

        assertFalse(Files.exists(fileOf(newName, saved)));
        assertArrayEquals(THEIRS, Files.readAllBytes(fileOf(oldName, saved)));
    }

    @Test
    void aCopyForAnotherConversationHoldsTheFile() throws IOException {
        var saved = savedBeforeTheRename("image/png");

        var copy = Tx.run(() -> {
            var side = ConversationService.create(Agent.findById(agentId), "web", "jclaw1476-side");
            try {
                MessageAttachment made = AttachmentService.copyInto(MessageAttachment.findById(saved.id),
                        ConversationService.appendUserMessage(side, "Look at this."));
                made.save();
                return made;
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        });

        assertFalse(copy.deleted, "the copy has a file");
        assertArrayEquals(SAVED, Files.readAllBytes(fileOf(newName, copy)));
        assertArrayEquals(SAVED, Files.readAllBytes(fileOf(newName, saved)), "the first conversation keeps its own");
    }

    // --- helpers ---

    /** A file saved for the agent, which is then {@link #renamed}; the row as a thread with no transaction holds it. */
    private MessageAttachment savedBeforeTheRename(String mimeType) {
        var saved = Tx.run(() -> {
            Message message = Message.findById(messageId);
            return AttachmentService.persistGeneratedAttachment(message.conversation.agent, message, SAVED, mimeType, null,
                    "saved");
        });
        renamed(saved);
        return Tx.run(() -> MessageAttachment.findById(saved.id));
    }

    /** Renames the agent, and gives a new one its old name and a file of its own where {@code saved} was. */
    private void renamed(MessageAttachment saved) {
        Tx.run(() -> AgentService.update(Agent.findById(agentId), newName, "openrouter", "gpt-4.1", true));
        newAgentId = Tx.run(() -> AgentService.create(oldName, "openrouter", "gpt-4.1").id);
        var theirs = fileOf(oldName, saved);
        try {
            Files.createDirectories(theirs.getParent());
            Files.write(theirs, THEIRS);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static Path fileOf(String agentName, MessageAttachment att) {
        return AgentService.workspacePath(agentName).resolve(pathOf(att));
    }

    private static String pathOf(MessageAttachment att) {
        var leaf = att.storagePath.substring(att.storagePath.lastIndexOf('/') + 1);
        return "attachments/" + att.message.conversation.id + "/" + leaf;
    }

    private static String base64(byte[] bytes) {
        return Base64.getEncoder().encodeToString(bytes);
    }

    private static String addressOf(HttpServer server) {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private static HttpServer answering(String path, String body, List<String> requests) throws IOException {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        answer(server, path, body, requests);
        server.start();
        return server;
    }

    private static void answer(HttpServer server, String path, String body, List<String> requests) {
        server.createContext(path, exchange -> {
            requests.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            LlmReplyFixture.send(exchange, body);
        });
    }
}
