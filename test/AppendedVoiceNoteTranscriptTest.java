import llm.ProviderRegistry;
import mockwebserver3.Dispatcher;
import mockwebserver3.MockResponse;
import mockwebserver3.MockWebServer;
import mockwebserver3.RecordedRequest;
import models.MessageAttachment;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import services.AgentService;
import services.AttachmentService;
import services.ConfigService;
import services.ConversationService;
import services.EventLogger;
import services.Tx;
import services.transcription.PendingTranscripts;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.time.Duration;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * JCLAW-165: a voice note appended to a conversation goes to the transcription engine on a thread of its own, its
 * pending transcript completes with the engine's text, and that text is saved on its attachment's row; an engine that
 * fails completes it with "" and leaves the row's transcript unset. The engine is asked only once the append commits,
 * and never when it rolls back. Not transactional: the transcription thread reads what the append committed.
 */
class AppendedVoiceNoteTranscriptTest extends UnitTest {

    private static final List<String> ENGINE_KEYS =
            List.of("transcription.provider", "provider.openrouter.baseUrl", "provider.openrouter.apiKey");

    private Map<String, String> priorConfig;
    private MockWebServer engine;
    private String agentName;
    private long conversationId;
    /** Set before the append commits; the engine's thread reads it too. */
    private volatile Long attachmentId;

    @BeforeEach
    void setUp() throws IOException {
        // A key that was unset maps to null, which Collectors.toMap refuses.
        priorConfig = ENGINE_KEYS.stream()
                .collect(HashMap::new, (prior, key) -> prior.put(key, ConfigService.get(key)), Map::putAll);
        engine = new MockWebServer();
        engine.start();
        ConfigService.set("transcription.provider", "openrouter");
        ConfigService.set("provider.openrouter.baseUrl", engine.url("/v1").toString());
        ConfigService.set("provider.openrouter.apiKey", "test-key");
        agentName = "voice-note-" + UUID.randomUUID().toString().substring(0, 8);
        conversationId = Tx.run(() -> ConversationService.create(
                AgentService.create(agentName, "openrouter", "test-model"), "web", "admin").id);
    }

    @AfterEach
    void tearDown() throws IOException {
        PendingTranscripts.consume(attachmentId);
        engine.close();
        for (var prior : priorConfig.entrySet()) {
            if (prior.getValue() == null) ConfigService.delete(prior.getKey());
            else ConfigService.set(prior.getKey(), prior.getValue());
        }
        ProviderRegistry.refresh();
        var workspace = AgentService.workspacePath(agentName);
        if (!Files.exists(workspace)) return;
        try (var paths = Files.walk(workspace)) {
            for (var path : paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
        }
    }

    @Test
    void aVoiceNoteIsTranscribedAndItsTranscriptSavedOnItsAttachmentRow() throws Exception {
        engine.enqueue(meetAtNoon());

        appendVoiceNote();

        assertEquals("Meet at noon.", transcript().get(10, TimeUnit.SECONDS));
        assertEquals("Meet at noon.", storedTranscript());
    }

    @Test
    void transcriptFinishingBeforeTheAttachmentCommitsIsStillSaved() throws Exception {
        engine.enqueue(meetAtNoon());

        appendVoiceNote(this::awaitTranscriptMadeTooEarly);

        assertEquals("Meet at noon.", transcript().get(10, TimeUnit.SECONDS));
        assertEquals("Meet at noon.", storedTranscript());
    }

    @Test
    void aVoiceNoteWhoseAppendRollsBackIsNotSentToTheEngineAndItsTranscriptEndsEmpty() throws Exception {
        engine.enqueue(meetAtNoon());
        engine.enqueue(meetAtNoon());
        var refused = new IllegalStateException("the append's transaction fails");

        assertSame(refused, assertThrows(IllegalStateException.class, () -> appendVoiceNote(() -> {
            awaitTranscriptMadeTooEarly();
            throw refused;
        })));

        assertEquals("", transcript().get(10, TimeUnit.SECONDS));
        PendingTranscripts.consume(attachmentId);
        // A request for the rolled-back note would reach the engine before the next note's.
        appendVoiceNote();
        assertEquals("Meet at noon.", transcript().get(10, TimeUnit.SECONDS));
        assertEquals(1, engine.getRequestCount());
    }

    @Test
    void aTranscriptWhoseAttachmentIsDeletedMeanwhileIsLoggedNamingTheAttachment() {
        engine.setDispatcher(new Dispatcher() {
            @Override
            public MockResponse dispatch(RecordedRequest request) {
                Tx.run(() -> MessageAttachment.delete("id = ?1", attachmentId));
                return meetAtNoon();
            }
        });

        var logged = EventLogger.captureMatchingForTest(e -> "transcription".equals(e.category()), _ -> {
            appendVoiceNote();
            AwaitFixture.await().atMost(Duration.ofSeconds(10)).until(() -> transcript().isDone());
        });

        assertEquals("Meet at noon.", transcript().join());
        assertEquals(List.of("WARN Transcript of attachment " + attachmentId
                        + " was not saved: the attachment no longer exists"),
                logged.stream().filter(e -> e.message().contains(" " + attachmentId + " "))
                        .map(e -> e.level() + " " + e.message()).toList());
    }

    @Test
    void aVoiceNoteTheEngineFailsOnCompletesWithNothingLeavesTheTranscriptUnsetAndIsLogged() {
        engine.enqueue(new MockResponse.Builder().code(500).body("{\"error\":\"engine down\"}").build());

        var logged = EventLogger.captureMatchingForTest(e -> "transcription".equals(e.category()), _ -> {
            appendVoiceNote();
            AwaitFixture.await().atMost(Duration.ofSeconds(10)).until(() -> transcript().isDone());
        });

        assertEquals("", transcript().join());
        assertNull(storedTranscript());
        var prefix = "Transcription failed for attachment " + attachmentId + ": ";
        assertEquals(List.of("WARN " + prefix + "openrouter transcription failed: HTTP 500 Server Error"
                        + " — {\"error\":\"engine down\"}"),
                logged.stream().filter(e -> e.message().startsWith(prefix))
                        .map(e -> e.level() + " " + e.message()).toList());
    }

    /** A voice note sent in the conversation as an upload is, through the staging folder. */
    private void appendVoiceNote() {
        appendVoiceNote(() -> {});
    }

    /** {@link #appendVoiceNote()}, with {@code beforeCommit} run last in the transaction that appends it. */
    private void appendVoiceNote(Runnable beforeCommit) {
        try {
            var uuid = UUID.randomUUID().toString();
            var staging = Files.createDirectories(AgentService.acquireWorkspacePath(agentName, "attachments/staging"));
            var mp3 = mp3();
            Files.write(staging.resolve(uuid + ".mp3"), mp3);
            Tx.run(() -> {
                var sent = ConversationService.appendUserMessage(ConversationService.findById(conversationId),
                        "listen", List.of(new AttachmentService.Input(uuid, "clip.mp3", "audio/mpeg", mp3.length,
                                "AUDIO")));
                MessageAttachment att = MessageAttachment.find("message.id = ?1", sent.id).first();
                attachmentId = att.id;
                beforeCommit.run();
            });
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Keeps the append's transaction open long enough for an engine asked before it ends to have answered. */
    private void awaitTranscriptMadeTooEarly() {
        transcript().copy().completeOnTimeout("", 1, TimeUnit.SECONDS).join();
    }

    /** An ID3 header and an MPEG frame sync, which the attachment's sniff reads as audio/mpeg. */
    private static byte[] mp3() {
        var bytes = new byte[128];
        bytes[0] = 'I';
        bytes[1] = 'D';
        bytes[2] = '3';
        bytes[3] = 0x03;
        bytes[10] = (byte) 0xFF;
        bytes[11] = (byte) 0xFB;
        bytes[12] = (byte) 0x90;
        return bytes;
    }

    private static MockResponse meetAtNoon() {
        return new MockResponse.Builder().code(200).addHeader("Content-Type", "application/json")
                .body("{\"text\":\"Meet at noon.\"}").build();
    }

    private CompletableFuture<String> transcript() {
        return PendingTranscripts.lookup(attachmentId)
                .orElseThrow(() -> new AssertionError("no transcription started for attachment " + attachmentId));
    }

    private String storedTranscript() {
        return Tx.run(() -> MessageAttachment.<MessageAttachment>findById(attachmentId).transcript);
    }
}
