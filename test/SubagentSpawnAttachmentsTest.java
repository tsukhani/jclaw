import agents.AgentExecutionSink;
import agents.AgentRunner;
import agents.ConversationSink;
import agents.DangerousActionGate;
import agents.MediaSwitches;
import agents.ParallelToolExecutor;
import agents.TaskRunSink;
import agents.ToolContext;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import llm.LlmResilience;
import llm.LlmTypes.ChatMessage;
import llm.LlmTypes.FunctionCall;
import llm.LlmTypes.ToolCall;
import llm.ProviderRegistry;
import models.Agent;
import models.Conversation;
import models.Message;
import models.MessageAttachment;
import models.MessageRole;
import models.SubagentRun;
import models.Task;
import models.TaskRun;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import play.db.jpa.JPA;
import play.test.Fixtures;
import play.test.UnitTest;
import services.AgentService;
import services.AttachmentService;
import services.ConfigService;
import services.ConversationQueue;
import services.ConversationService;
import services.NotificationBus;
import services.SubagentRegistry;
import services.Tx;
import services.UploadLimits;
import services.UvProbe;
import services.transcription.FfmpegProbe;
import services.video.FrameSampler;
import tools.DiarizeAudioTool;
import tools.SubagentSpawnTool;
import tools.SubagentSpawnTool.ChildSetupStep;
import utils.AppClock;
import utils.CircuitBreakers;
import utils.GsonHolder;

import javax.imageio.ImageIO;
import javax.sound.sampled.AudioFileFormat;
import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioInputStream;
import javax.sound.sampled.AudioSystem;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * JF-1006: {@code subagent_spawn} hands the child the files its call names, as the child's first message's own
 * attachments, or starts no child. Each spawn is dispatched as a turn's tool round, against a stub model server.
 */
class SubagentSpawnAttachmentsTest extends UnitTest {

    private static final String SEES = "attachment-eyes";
    private static final String TASK = "Describe the picture.";
    private static final Set<String> NO_FILE_TOOLS = Set.of(SubagentSpawnTool.TOOL_NAME, "web_search");
    private static final Set<String> FILE_TOOLS = Set.of(SubagentSpawnTool.TOOL_NAME, "filesystem");
    private static final String NO_FILE_ACCESS = "this turn has no tool that opens workspace files, so only an "
            + "attachment of this conversation can be passed on";
    private static final String NOT_THE_OWNERS = "Error: this turn is not the owner's, and only the owner's turn can give "
            + "a subagent files. Spawning again with 'attachments' will be refused too. No subagent was started.";
    private static final String WATCHES_VIDEO = "\"supportsVideo\":true";
    private static final String TAKES_TEXT_ALONE = "\"supportsVision\":false";
    /** The box an MP4 starts with, which is all that says what the file is; no program can sample it. */
    private static final byte[] CLIP = {0, 0, 0, 20, 'f', 't', 'y', 'p', 'i', 's', 'o', 'm', 0, 0, 2, 0, 'm', 'p', '4', '1'};
    private static final String CAPTION = "A black rectangle.";
    private static final String TRANSCRIPT = "The meeting moved to noon.";

    private final List<JsonObject> requests = new CopyOnWriteArrayList<>();
    private final Map<String, String> priorConfig = new HashMap<>();
    private HttpServer llmServer;
    private ExecutorService serverThreads;
    private String provider;
    private Agent parent;
    private Conversation chat;

    @BeforeEach
    void setUp() throws Exception {
        Fixtures.deleteDatabase();
        ToolRegistryFixture.canonicalForTest();
        llmServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        serverThreads = Executors.newCachedThreadPool();
        llmServer.setExecutor(serverThreads);
        llmServer.createContext("/chat/completions", exchange -> {
            requests.add(JsonParser.parseString(new String(exchange.getRequestBody().readAllBytes(),
                    StandardCharsets.UTF_8)).getAsJsonObject());
            LlmReplyFixture.send(exchange, """
                    {"choices":[{"index":0,"message":{"role":"assistant","content":"A red square."},
                     "finish_reason":"stop"}],"usage":{"prompt_tokens":10,"completion_tokens":5}}""");
        });
        llmServer.start();
        provider = "jf1006-" + UUID.randomUUID().toString().substring(0, 8);
        ConfigService.set("provider." + provider + ".baseUrl",
                "http://127.0.0.1:" + llmServer.getAddress().getPort());
        ConfigService.set("provider." + provider + ".apiKey", "sk-test");
        listModelWith("\"supportsVision\":true,\"supportsAudio\":true");
        parent = Tx.run(() -> AgentService.create("spawner-" + provider, provider, SEES));
        chat = conversation("web", "admin");
    }

    @AfterEach
    void tearDown() {
        SubagentSpawnTool.failChildSetupStepForTest(null, 0);
        UvProbe.setForTest(null);
        try {
            awaitEveryRunEnded();
            Tx.run(() -> {
                Agent agent = Agent.findById(parent.id);
                if (agent != null) AgentService.delete(agent);
            });
        } finally {
            llmServer.stop(0);
            serverThreads.shutdownNow();
            for (var suffix : new String[] {".baseUrl", ".apiKey", ".models"}) {
                ConfigService.delete("provider." + provider + suffix);
            }
            ConfigService.delete(UploadLimits.KEY_MAX_IMAGE_BYTES);
            ConfigService.delete(UploadLimits.KEY_MAX_FILES);
            priorConfig.forEach((key, prior) -> {
                if (prior == null) ConfigService.delete(key);
                else ConfigService.set(key, prior);
            });
            ProviderRegistry.refresh();
            CircuitBreakers.remove(LlmResilience.breakerName(provider));
            ToolRegistryFixture.release();
        }
    }

    @Test
    void anAttachmentOfTheChatReachesTheChildsModelAsTheSamePicture() throws Exception {
        var picture = png(64, 48);
        var upload = upload(chat, "square.png", picture);

        var result = completed(spawn(chat, NO_FILE_TOOLS, spawnOf(TASK, List.of(upload.uuid))));

        assertEquals("A red square.", result.get("reply").getAsString());
        assertEquals(List.of(dataUrl("image/png", picture)), picturesSent(requests.getLast()));
        var delivered = attachmentsOf(firstUserMessage(childConversation(result)));
        assertEquals(List.of("square.png"), delivered.stream().map(a -> a.originalFilename).toList());
        assertEquals(List.of(MessageAttachment.KIND_IMAGE), delivered.stream().map(a -> a.kind).toList());
        assertArrayEquals(picture, bytesOf(upload.uuid), "the chat keeps its own file");
        assertEquals(List.of(), staged());
    }

    @Test
    void theChildCountsThePicturesTokensAsAnOperatorsUploadDoes() throws Exception {
        var picture = png(640, 480);
        var other = conversation("web", "admin-2");
        AgentRunner.run(parent, other, TASK, List.of(stage("square.png", picture)));
        var upload = upload(chat, "square.png", picture);

        var result = completed(spawn(chat, NO_FILE_TOOLS, spawnOf(TASK, List.of(upload.uuid))));

        var uploaded = imageTokens(other.id);
        assertTrue(uploaded > 0, "control: an operator's upload counts image tokens");
        assertEquals(uploaded, imageTokens(childConversation(result)));
    }

    @Test
    void aWorkspacePathThatNamesNoFileStartsNoChild() {
        var result = spawn(chat, FILE_TOOLS, spawnOf(TASK, List.of("pictures/missing.png")));

        assertEquals("Error: attachment 'pictures/missing.png' cannot be delivered: there is no such file in your "
                + "workspace. No subagent was started.", result);
        assertNothingStarted();
    }

    // --- which files a call can name ---

    @Test
    void theAttachmentsPathOpensItOnATurnWithoutFileTools() throws Exception {
        var picture = png(64, 48);
        var upload = upload(chat, "square.png", picture);

        completed(spawn(chat, NO_FILE_TOOLS, spawnOf(TASK, List.of("attachments/" + chat.id + "/" + upload.uuid + ".png"))));

        assertEquals(List.of(dataUrl("image/png", picture)), picturesSent(requests.getLast()));
    }

    @Test
    void aWorkspaceFileReachesTheChildOnATurnWithFileTools() throws Exception {
        var picture = png(64, 48);
        var file = write("pictures/square.png", picture);

        var result = completed(spawn(chat, FILE_TOOLS, spawnOf(TASK, List.of("pictures/square.png"))));

        assertEquals(List.of(dataUrl("image/png", picture)), picturesSent(requests.getLast()));
        assertEquals(List.of("square.png"), namesOf(childConversation(result)));
        assertArrayEquals(picture, Files.readAllBytes(file), "the workspace keeps its own file");
        assertEquals(List.of(), staged());
    }

    @Test
    void severalFilesReachTheChildInTheOrderNamed() throws Exception {
        var first = png(64, 48);
        var second = png(48, 64);
        var upload = upload(chat, "first.png", first);
        write("second.png", second);

        completed(spawn(chat, FILE_TOOLS, spawnOf(TASK, List.of(upload.uuid, "second.png"))));

        assertEquals(List.of(dataUrl("image/png", first), dataUrl("image/png", second)),
                picturesSent(requests.getLast()));
    }

    // --- each kind of file, as the child's model takes it ---

    @Test
    void anAudioFileReachesAModelThatHearsAudioAsAudio() throws Exception {
        var sound = wav();
        write("note.wav", sound);

        completed(spawn(chat, FILE_TOOLS, spawnOf("Summarize the note.", List.of("note.wav"))));

        assertEquals(List.of(Base64.getEncoder().encodeToString(sound)), audioSent(requests.getLast()));
    }

    @Test
    void aRecordingReachesAModelWithoutAudioAsTheTranscriptOfTheCloudModel() throws Exception {
        listModelWith(TAKES_TEXT_ALONE);
        var uploads = new CopyOnWriteArrayList<String>();
        transcribe("/speech/audio/transcriptions", """
                {"text":"%s"}""".formatted(TRANSCRIPT), uploads);
        openRouterAt("/speech");
        configure("transcription.provider", "openrouter");
        var sound = wav();
        write("note.wav", sound);

        var result = completed(spawn(chat, FILE_TOOLS, spawnOf("Summarize the note.", List.of("note.wav"))));

        assertEquals("Summarize the note." + transcribed(result), textSent(requests.getLast()));
        assertEquals(1, uploads.size());
        assertTrue(uploads.getFirst().contains(new String(sound, StandardCharsets.ISO_8859_1)),
                "the transcription model is sent the recording");
    }

    @Test
    void aRecordingReachesAModelWithoutAudioAsTheTranscriptOfTheLocalModel() throws Exception {
        listModelWith(TAKES_TEXT_ALONE);
        var asked = new CopyOnWriteArrayList<String>();
        answer("/health", """
                {"model":"asr"}""", new ArrayList<>());
        transcribe("/transcribe", """
                {"segments":[{"startMs":0,"endMs":100,"text":"%s"}]}""".formatted(TRANSCRIPT), asked);
        configure("transcription.asr.local.port", String.valueOf(llmServer.getAddress().getPort()));
        configure("transcription.provider", "whisper-local");
        UvProbe.setForTest(new UvProbe.ProbeResult(true, "the sidecar is this test's server"));
        write("note.wav", wav());

        var result = completed(spawn(chat, FILE_TOOLS, spawnOf("Summarize the note.", List.of("note.wav"))));

        assertEquals("Summarize the note." + transcribed(result), textSent(requests.getLast()));
        assertEquals(List.of(workspace().resolve(childsFile(result)).toAbsolutePath().toString()), asked.stream()
                .map(body -> JsonParser.parseString(body).getAsJsonObject().get("audio_path").getAsString()).toList());
    }

    @Test
    void aChildCanDiarizeTheRecordingItWasGiven() throws Exception {
        configure(DiarizeAudioTool.PROVIDER_KEY, provider);
        configure(DiarizeAudioTool.MODEL_KEY, SEES);
        var sound = wav();
        write("note.wav", sound);
        var result = completed(spawn(chat, FILE_TOOLS, spawnOf("Summarize the note.", List.of("note.wav"))));
        Agent child = Tx.run(() -> ((Conversation) Conversation.findById(childConversation(result))).agent);
        requests.clear();

        var transcript = ToolContext.withScope(childConversation(result), null, null, null, null,
                () -> new DiarizeAudioTool().execute("{}", child));

        assertEquals("Diarized transcript of note.wav (via " + provider + " " + SEES + "):\n\nA red square.", transcript);
        assertEquals(List.of(Base64.getEncoder().encodeToString(sound)), audioSent(requests.getFirst()));
    }

    @Test
    void aVideoReachesAModelThatWatchesVideoWhole() throws Exception {
        listModelWith(WATCHES_VIDEO);
        write("clip.mp4", CLIP);

        completed(spawn(chat, FILE_TOOLS, spawnOf("Describe the clip.", List.of("clip.mp4"))));

        assertEquals(List.of(dataUrl("video/mp4", CLIP)), clipsSent(requests.getLast()));
    }

    @Test
    void aVideoReachesAModelWithVisionAloneAsTheFramesAnUploadOfItGives() throws Exception {
        assumeTrue(FfmpegProbe.isAvailable(), "ffmpeg required");
        var upload = upload(chat, "clip.mp4", testPattern());

        completed(spawn(chat, NO_FILE_TOOLS, spawnOf("Describe the clip.", List.of(upload.uuid))));

        var frames = FrameSampler.sample(upload).frames();
        assertEquals(2, frames.size(), "a 4-second clip gives two frames");
        assertEquals(frames.stream().map(f -> dataUrl("image/jpeg", f.jpeg())).toList(),
                picturesSent(requests.getLast()));
    }

    // --- a file of the chat, by the path its turn showed the model ---

    @ParameterizedTest
    @ValueSource(strings = {WATCHES_VIDEO, "\"supportsVision\":true", TAKES_TEXT_ALONE})
    void aVideoOfTheChatIsPassedOnByThePathItsModelWasShown(String takes) throws Exception {
        listModelWith(takes);
        var clip = stage("clip.mp4", CLIP);
        AgentRunner.run(parent, chat, "Have a subagent watch this.", List.of(clip));
        var shown = pathShown(requests.getLast());
        assertEquals("attachments/" + chat.id + "/" + clip.attachmentId() + ".mp4", shown);

        var result = completed(spawn(chat, NO_FILE_TOOLS, spawnOf("Describe the clip.", List.of(shown))));

        var delivered = attachmentsOf(firstUserMessage(childConversation(result)));
        assertEquals(List.of(MessageAttachment.KIND_VIDEO), delivered.stream().map(a -> a.kind).toList());
        assertArrayEquals(CLIP, bytesOf(delivered.getFirst().uuid));
        assertEquals(WATCHES_VIDEO.equals(takes) ? List.of(dataUrl("video/mp4", CLIP)) : List.of(),
                clipsSent(requests.getLast()));
    }

    @Test
    void aVoiceNoteSentWithoutWordsIsPassedOnByThePathItsModelWasShown() throws Exception {
        var owners = conversation("telegram", "owner");
        var sound = wav();
        var note = stage("note.wav", sound);
        AgentRunner.run(parent, owners, "", List.of(note));
        var shown = pathShown(requests.getLast());
        assertEquals("attachments/" + owners.id + "/" + note.attachmentId() + ".wav", shown);

        completed(spawn(owners, NO_FILE_TOOLS, spawnOf("Summarize the note.", List.of(shown))));

        assertEquals(List.of(Base64.getEncoder().encodeToString(sound)), audioSent(requests.getLast()));
    }

    // --- which files are refused ---

    @Test
    void aWorkspaceFileIsRefusedOnATurnWithoutFileTools() throws Exception {
        write("square.png", png(64, 48));

        assertRefused("square.png", NO_FILE_ACCESS, NO_FILE_TOOLS);
    }

    @Test
    void anotherConversationsAttachmentIsRefusedByItsId() throws Exception {
        var elsewhere = upload(conversation("web", "admin-2"), "square.png", png(64, 48));

        assertRefused(elsewhere.uuid, "this conversation has no such attachment", FILE_TOOLS);
    }

    @Test
    void anotherConversationsAttachmentIsRefusedByItsPathOnATurnWithoutFileTools() throws Exception {
        var other = conversation("web", "admin-2");
        var elsewhere = upload(other, "square.png", png(64, 48));

        assertRefused("attachments/" + other.id + "/" + elsewhere.uuid + ".png", NO_FILE_ACCESS, NO_FILE_TOOLS);
    }

    @Test
    void anAttachmentTheOwnerDeletedIsRefused() throws Exception {
        var upload = upload(chat, "square.png", png(64, 48));
        Tx.run(() -> {
            MessageAttachment row = MessageAttachment.findByUuid(upload.uuid);
            row.deleted = true;
            row.save();
        });

        assertRefused(upload.uuid, "this conversation has no such attachment", FILE_TOOLS);
    }

    @Test
    void anAttachmentWhoseFileIsGoneIsRefused() throws Exception {
        var upload = upload(chat, "square.png", png(64, 48));
        Files.delete(workspace().resolve("attachments/" + chat.id + "/" + upload.uuid + ".png"));

        assertRefused(upload.uuid, "its file is no longer in the workspace", FILE_TOOLS);
    }

    @Test
    void aFolderIsRefused() throws Exception {
        write("pictures/square.png", png(64, 48));

        assertRefused("pictures", "there is no such file in your workspace", FILE_TOOLS);
    }

    /** A link put where the upload was would otherwise carry any file's bytes to the child's model. */
    @Test
    void anAttachmentWhoseFileIsAHardLinkOutOfTheWorkspaceIsRefused() throws Exception {
        var upload = upload(chat, "square.png", png(64, 48));
        var stored = "attachments/" + chat.id + "/" + upload.uuid + ".png";
        var outside = Files.write(workspace().resolveSibling(parent.name + "-outside.png"), png(32, 32));
        try {
            Files.delete(workspace().resolve(stored));
            Files.createLink(workspace().resolve(stored), outside);

            assertRefused(upload.uuid, "reading it failed: Path '" + stored
                    + "' is a hardlink (nlink=2); rejected to prevent cross-sandbox inode aliasing.", NO_FILE_TOOLS);
        } finally {
            Files.delete(outside);
        }
    }

    @Test
    void aPathOutOfTheWorkspaceIsRefused() throws Exception {
        var outside = Files.write(workspace().resolveSibling(parent.name + "-outside.png"), png(64, 48));
        try {
            Files.createSymbolicLink(workspace().resolve("symbolic.png"), outside);
            Files.createLink(workspace().resolve("hard.png"), outside);

            for (var path : List.of("../" + outside.getFileName(), outside.toAbsolutePath().toString(),
                    "symbolic.png", "hard.png", "nul\0.png")) {
                assertRefused(path, "it is not a path of a file of its own inside your workspace", FILE_TOOLS);
            }
        } finally {
            Files.delete(outside);
        }
    }

    @Test
    void aSkillsCredentialsAreRefused() throws Exception {
        write("skills/camera/credentials/badge.png", png(64, 48));

        assertRefused("skills/camera/credentials/badge.png", "it is in a skill's credentials folder", FILE_TOOLS);
    }

    @ParameterizedTest
    @ValueSource(strings = {"notes.png", "notes.svg", "notes.mp3", "notes.mp4"})
    void aTextFileIsRefusedWhateverItsName(String name) throws Exception {
        write(name, "Not a picture.".getBytes(StandardCharsets.UTF_8));

        assertRefused(name, "its content is text/plain, and only an image, audio or video can be attached", FILE_TOOLS);
    }

    @ParameterizedTest
    @ValueSource(strings = {"junk.png", "junk.svg", "junk.mp3", "junk.mp4", "junk.mkv"})
    void aFileWhoseBytesAreNoKnownTypeIsRefusedWhateverItsName(String name) throws Exception {
        write(name, new byte[] {1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12});

        assertRefused(name, "its content is application/octet-stream, and only an image, audio or video can be attached",
                FILE_TOOLS);
    }

    @Test
    void anEmptyFileIsRefused() throws Exception {
        write("empty.png", new byte[0]);

        assertRefused("empty.png", "the file is empty", FILE_TOOLS);
    }

    /** A Matroska or an Ogg file starts alike whether it holds a video or a recording, so its name says which. */
    @ParameterizedTest
    @CsvSource({
            "clip.mkv, video/x-matroska, 1A45DFA3A34286810142F7810142F2810442F381084282886D6174726F736B614287810442858102",
            "clip.ogv, video/ogg, 4F6767530002000000000000000000000000000000000000000000011E"})
    void aContainerThatHoldsEitherKindIsTakenForWhatItsNameSays(String name, String mime, String hex) throws Exception {
        listModelWith(WATCHES_VIDEO);
        var clip = HexFormat.of().parseHex(hex);
        write(name, clip);

        completed(spawn(chat, FILE_TOOLS, spawnOf("Describe the clip.", List.of(name))));

        assertEquals(List.of(dataUrl(mime, clip)), clipsSent(requests.getLast()));
    }

    @Test
    void aPictureAtTheSizeLimitIsDeliveredAndOneByteOverIsRefused() throws Exception {
        var picture = png(64, 48);
        write("square.png", picture);
        ConfigService.set(UploadLimits.KEY_MAX_IMAGE_BYTES, String.valueOf(picture.length - 1));

        assertRefused("square.png", "it is %d bytes, over the limit of %d for image"
                .formatted(picture.length, picture.length - 1), FILE_TOOLS);

        ConfigService.set(UploadLimits.KEY_MAX_IMAGE_BYTES, String.valueOf(picture.length));
        completed(spawn(chat, FILE_TOOLS, spawnOf(TASK, List.of("square.png"))));
        assertEquals(List.of(dataUrl("image/png", picture)), picturesSent(requests.getLast()));
    }

    @Test
    void asManyFilesAsAMessageTakesAreDeliveredAndOneMoreIsRefused() throws Exception {
        write("square.png", png(64, 48));
        ConfigService.set(UploadLimits.KEY_MAX_FILES, "2");

        assertEquals("Error: a subagent takes at most 2 attachments, and 3 were named. No subagent was started.",
                spawn(chat, FILE_TOOLS, spawnOf(TASK, List.of("square.png", "square.png", "square.png"))));
        assertNothingStarted();

        completed(spawn(chat, FILE_TOOLS, spawnOf(TASK, List.of("square.png", "square.png"))));
        assertEquals(2, picturesSent(requests.getLast()).size());
    }

    @Test
    void oneFileThatCannotBeDeliveredLeavesNoCopyOfTheOthers() throws Exception {
        write("square.png", png(64, 48));

        assertEquals(undeliverable("missing.png", "there is no such file in your workspace"),
                spawn(chat, FILE_TOOLS, spawnOf(TASK, List.of("square.png", "missing.png"))));
        assertNothingStarted();
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"square.png\"", "{\"path\":\"square.png\"}", "[7]", "[null]", "[\" \"]",
            "[[\"square.png\"]]"})
    void aMalformedListIsRefused(String attachments) {
        var malformed = "Error: 'attachments' must be a list of strings, each the id or the path of an attachment in "
                + "this conversation, or the path of a file in your workspace. No subagent was started.";

        assertEquals(malformed, spawn(chat, FILE_TOOLS, """
                {"task":"Describe the picture.","attachments":%s}""".formatted(attachments)));
        assertEquals(malformed, spawn(chat, FILE_TOOLS, """
                {"tasks":[{"task":"Describe the picture.","attachments":%s}]}""".formatted(attachments)));
        assertNothingStarted();
    }

    // --- whose turn, and which child ---

    @Test
    void aGuestsTurnGivesNoFilesNotEvenItsOwn() throws Exception {
        var guests = conversation("telegram", "guest");
        var upload = upload(guests, "square.png", png(64, 48));

        assertEquals(NOT_THE_OWNERS, round(guests, FILE_TOOLS, false, spawnOf(TASK, List.of(upload.uuid))));
        assertEquals(NOT_THE_OWNERS, round(guests, FILE_TOOLS, false, GsonHolder.GSON.toJson(
                Map.of("tasks", List.of(TASK), "attachments", List.of(upload.uuid)))));
        assertNothingStarted();
    }

    @Test
    void theOwnersTurnInAChannelGivesItsFiles() throws Exception {
        var owners = conversation("telegram", "owner");
        var picture = png(64, 48);
        var upload = upload(owners, "square.png", picture);

        completed(spawn(owners, NO_FILE_TOOLS, spawnOf(TASK, List.of(upload.uuid))));

        assertEquals(List.of(dataUrl("image/png", picture)), picturesSent(requests.getLast()));
    }

    @Test
    void anInlineChildIsRefused() throws Exception {
        write("square.png", png(64, 48));

        assertEquals("Error: mode=\"inline\" takes no 'attachments': only a child in its own conversation is given files; "
                + "use mode=\"session\". No subagent was started.", spawn(chat, FILE_TOOLS, GsonHolder.GSON.toJson(
                        Map.of("task", TASK, "mode", "inline", "attachments", List.of("square.png")))));
        assertNothingStarted();
    }

    @Test
    void aCodingHarnessIsRefused() throws Exception {
        write("square.png", png(64, 48));

        assertEquals("Error: runtime=\"acp\" takes no 'attachments': a coding harness is given only the task's text. No "
                + "subagent was started.", spawn(chat, FILE_TOOLS, GsonHolder.GSON.toJson(
                        Map.of("task", TASK, "runtime", "acp", "attachments", List.of("square.png")))));
        assertNothingStarted();
    }

    @Test
    void aModelWithoutVisionIsGivenTheCaptionAnUploadOfThePictureGives() throws Exception {
        listModelWith(TAKES_TEXT_ALONE);
        answer("/eyes/chat/completions", """
                {"choices":[{"index":0,"message":{"role":"assistant","content":"%s"},"finish_reason":"stop"}]}"""
                .formatted(CAPTION), new ArrayList<>());
        openRouterAt("/eyes");
        configure("caption.provider", "openrouter");
        configure("caption.model", "jf1006/captioner");
        var picture = stage("square.png", png(64, 48));
        AgentRunner.run(parent, chat, TASK, List.of(picture));
        assertEquals(TASK + captioned("attachments/" + chat.id + "/" + picture.attachmentId() + ".png"),
                textSent(requests.getLast()), "control: an operator's upload is captioned");

        var result = completed(spawn(chat, NO_FILE_TOOLS, spawnOf(TASK, List.of(picture.attachmentId()))));

        assertEquals(TASK + captioned(childsFile(result)), textSent(requests.getLast()));
        assertEquals(List.of(), picturesSent(requests.getLast()));
    }

    @Test
    void aModelWithoutVisionOrACaptionModelStillStartsAndIsToldItCannotViewThePicture() throws Exception {
        listModelWith(TAKES_TEXT_ALONE);
        configure("caption.provider", "");
        var upload = upload(chat, "square.png", png(64, 48));

        var result = completed(spawn(chat, NO_FILE_TOOLS, spawnOf(TASK, List.of(upload.uuid))));

        assertEquals(TASK + "\n\n[Image \"square.png\": a picture was sent here, but you cannot view pictures, so you "
                + "cannot know what it shows; tell the sender you cannot view pictures rather than asking for it again. "
                + "The file is in your workspace at \"" + childsFile(result) + "\", which you can move/copy/send with the "
                + "documents or filesystem tools]", textSent(requests.getLast()));
        assertEquals(List.of(), picturesSent(requests.getLast()));
    }

    @Test
    void theChildKeepsItsParentsMediaSwitches() throws Exception {
        var switches = new MediaSwitches(false, true, false, false, true, false);
        Tx.run(() -> {
            Agent agent = Agent.findById(parent.id);
            switches.setOn(agent);
            agent.save();
        });
        parent = Tx.run(() -> Agent.findById(parent.id));
        var upload = upload(chat, "square.png", png(64, 48));

        var result = completed(spawn(chat, NO_FILE_TOOLS, spawnOf(TASK, List.of(upload.uuid))));

        assertEquals(List.of(), picturesSent(requests.getLast()));
        assertEquals(switches, Tx.run(() -> {
            Conversation child = Conversation.findById(childConversation(result));
            return MediaSwitches.of(child.agent);
        }));
    }

    @Test
    void aSpawnThatNamesNoFilesSendsTheTaskAlone() {
        for (var args : List.of("""
                {"task":"Describe the picture."}""", """
                {"task":"Describe the picture.","attachments":null}""", spawnOf(TASK, List.of()))) {
            var result = completed(spawn(chat, FILE_TOOLS, args));

            assertEquals(TASK, textSent(requests.getLast()), args);
            assertEquals(List.of(), parts(requests.getLast()).toList(), args);
            assertEquals(List.of(), namesOf(childConversation(result)), args);
        }
    }

    // --- the other ways a child starts ---

    @Test
    void aBackgroundChildGetsTheFile() throws Exception {
        var picture = png(64, 48);
        var upload = upload(chat, "square.png", picture);

        var result = JsonParser.parseString(spawn(chat, NO_FILE_TOOLS, GsonHolder.GSON.toJson(
                Map.of("task", TASK, "async", true, "attachments", List.of(upload.uuid))))).getAsJsonObject();
        assertEquals("RUNNING", result.get("status").getAsString());
        awaitAnnounce();

        assertEquals(List.of(dataUrl("image/png", picture)), picturesSent(requests.getFirst()));
        assertEquals(List.of(), staged());
    }

    @Test
    void everyChildOfABatchGetsTheSharedFilesUnlessItsTaskNamesItsOwn() throws Exception {
        write("shared.png", png(64, 48));
        write("own.png", png(48, 64));

        spawn(chat, FILE_TOOLS, """
                {"attachments":["shared.png"],"tasks":["Alpha.",{"task":"Beta."},{"task":"Gamma.","attachments":null},
                 {"task":"Delta.","attachments":["own.png"]},{"task":"Epsilon.","attachments":[]}]}""");
        awaitEveryRunEnded();

        assertEquals(Map.of("Alpha.", List.of("shared.png"), "Beta.", List.of("shared.png"),
                "Gamma.", List.of("shared.png"), "Delta.", List.of("own.png"), "Epsilon.", List.of()), filesByTask());
        assertEquals(List.of(), staged());
    }

    @Test
    void oneBadFileRefusesTheWholeBatch() throws Exception {
        write("square.png", png(64, 48));

        assertEquals(undeliverable("missing.png", "there is no such file in your workspace"),
                spawn(chat, FILE_TOOLS, """
                        {"tasks":[{"task":"Alpha.","attachments":["square.png"]},
                         {"task":"Beta.","attachments":["missing.png"]}]}"""));
        assertNothingStarted();
    }

    @Test
    void aBatchChildThatCouldNotBeSetUpLeavesNoCopyAndTheRestGetTheirs() throws Exception {
        write("square.png", png(64, 48));
        SubagentSpawnTool.failChildSetupStepForTest(ChildSetupStep.RUN, 1);

        spawn(chat, FILE_TOOLS, """
                {"attachments":["square.png"],"tasks":["Alpha.","Beta."]}""");
        awaitEveryRunEnded();

        assertEquals(Map.of("Beta.", List.of("square.png")), filesByTask());
        assertEquals(List.of(), staged());
    }

    @Test
    void anOwnersTaskGivesItsChildAWorkspaceFileInlineOrNot() throws Exception {
        var picture = png(64, 48);
        write("square.png", picture);

        for (var mode : List.of("session", "inline")) {
            completed(spawnInFire("web", GsonHolder.GSON.toJson(
                    Map.of("task", TASK, "mode", mode, "attachments", List.of("square.png")))));

            assertEquals(List.of(dataUrl("image/png", picture)), picturesSent(requests.getLast()), mode);
        }
        assertEquals(List.of(), staged());
    }

    @Test
    void aTaskHasNoConversationToTakeAnAttachmentFrom() throws Exception {
        var upload = upload(chat, "square.png", png(64, 48));

        assertEquals(undeliverable(upload.uuid, "this turn has no conversation to take an attachment from"),
                spawnInFire("web", spawnOf(TASK, List.of(upload.uuid))));
        assertNothingStarted();
    }

    @Test
    void aGuestsTaskGivesNoFiles() throws Exception {
        write("square.png", png(64, 48));

        assertEquals(NOT_THE_OWNERS, spawnInFire("telegram", spawnOf(TASK, List.of("square.png"))));
        assertNothingStarted();
    }

    // --- what is left behind ---

    @ParameterizedTest
    @EnumSource(value = ChildSetupStep.class, names = {"CONVERSATION", "RUN"})
    void aChildThatCouldNotBeSetUpLeavesNoCopy(ChildSetupStep step) throws Exception {
        write("square.png", png(64, 48));
        SubagentSpawnTool.failChildSetupStepForTest(step, 1);

        var result = spawn(chat, FILE_TOOLS, spawnOf(TASK, List.of("square.png")));

        assertTrue(result.startsWith("Error: failed to "), result);
        assertNothingStarted();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aChildGoneBeforeItsMessageWasSavedLeavesNoCopy(boolean async) throws Exception {
        write("square.png", png(64, 48));
        var unsubscribe = NotificationBus.subscribeEvents((type, data) -> {
            if (NotificationBus.BUS_SUBAGENT_RUN_STARTED.equals(type)) {
                Tx.run(() -> SubagentRegistry.deleteRun((Long) data.get("runId")));
            }
        });
        try {
            spawn(chat, FILE_TOOLS, GsonHolder.GSON.toJson(
                    Map.of("task", TASK, "async", async, "attachments", List.of("square.png"))));
        } finally {
            unsubscribe.run();
        }
        if (async) awaitAnnounce();

        AwaitFixture.await().untilAsserted(this::assertNothingStarted);
    }

    @Test
    void aChildStoppedBeforeItsMessageWasSavedLeavesNoCopy() throws Exception {
        write("square.png", png(64, 48));
        var unsubscribe = NotificationBus.subscribeEvents((type, data) -> {
            if (NotificationBus.BUS_CONVERSATION_BUSY.equals(type) && Boolean.TRUE.equals(data.get("busy"))) {
                ConversationQueue.stop((Long) data.get("conversationId"));
            }
        });
        try {
            spawn(chat, FILE_TOOLS, spawnOf(TASK, List.of("square.png")));
        } finally {
            unsubscribe.run();
        }

        assertEquals(1L, (long) Tx.run(() -> SubagentRun.count()), "the child had started");
        assertEquals(List.of(), requests);
        assertEquals(List.of(), staged());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aChildWhoseMessageFailsToSaveOnceAFileHasMovedLeavesNoCopy(boolean async) throws Exception {
        write("square.png", png(64, 48));
        write("note.wav", wav());
        var lost = new CopyOnWriteArrayList<String>();
        var unsubscribe = NotificationBus.subscribeEvents((type, _) -> {
            if (NotificationBus.BUS_SUBAGENT_RUN_STARTED.equals(type)) {
                var leaf = staged().stream().filter(name -> name.endsWith(".wav")).findFirst().orElseThrow();
                assertDoesNotThrow(() -> Files.delete(stagingFolder().resolve(leaf)));
                lost.add(leaf);
            }
        });
        try {
            spawn(chat, FILE_TOOLS, GsonHolder.GSON.toJson(
                    Map.of("task", TASK, "async", async, "attachments", List.of("square.png", "note.wav"))));
        } finally {
            unsubscribe.run();
        }
        awaitEveryRunEnded();
        if (async) awaitAnnounce();

        assertEquals(1, lost.size(), "test precondition: one staged copy is gone before the child saves its message");
        SubagentRun run = Tx.run(() -> SubagentRun.<SubagentRun>findAll().getFirst());
        assertEquals("No staged attachment found for id " + lost.getFirst().replace(".wav", "") + " under "
                + stagingFolder(), run.outcome, "test precondition: the save failed at the second file");
        assertEquals(SubagentRun.Status.FAILED, run.status);
        assertEquals(List.of(), staged());
        // The folder is there because the first file had moved into it.
        assertEquals(List.of(), filesIn(workspace().resolve("attachments/" + run.childConversation.id)));
    }

    @Test
    void deletingTheRunDeletesTheChildsFilesAndNotTheChats() throws Exception {
        var picture = png(64, 48);
        var upload = upload(chat, "square.png", picture);
        var result = completed(spawn(chat, NO_FILE_TOOLS, spawnOf(TASK, List.of(upload.uuid))));
        var childs = workspace().resolve("attachments/" + childConversation(result));
        var runId = Long.valueOf(result.get("run_id").getAsString());

        assertThrows(IllegalStateException.class, () -> Tx.run(() -> {
            SubagentRegistry.deleteRun(runId);
            throw new IllegalStateException("rolled back");
        }));
        assertEquals(1, filesIn(childs).size(), "a delete that rolls back keeps the file");

        Tx.run(() -> SubagentRegistry.deleteRun(runId));

        assertFalse(Files.exists(childs));
        assertArrayEquals(picture, bytesOf(upload.uuid));
    }

    @Test
    void deletingAnAgentDeletesTheFilesOfTheWorkItHandedToAnother() throws Exception {
        var other = Tx.run(() -> AgentService.create("helper-" + provider, provider, SEES));
        try {
            var handedOff = Tx.run(() -> {
                var c = ConversationService.create(Agent.findById(other.id), SubagentSpawnTool.SUBAGENT_CHANNEL, null);
                c.parentConversation = Conversation.findById(chat.id);
                c.save();
                return c;
            });
            var own = Tx.run(() -> ConversationService.create(Agent.findById(other.id), "web", "admin"));
            var files = AgentService.workspacePath(other.name).resolve("attachments");
            for (var c : List.of(handedOff, own)) {
                Files.createDirectories(files.resolve(String.valueOf(c.id)));
                Files.write(files.resolve(c.id + "/square.png"), png(64, 48));
            }

            Tx.run(() -> AgentService.delete(Agent.findById(parent.id)));

            assertEquals(List.of(String.valueOf(own.id)), filesIn(files));
        } finally {
            Tx.run(() -> AgentService.delete(Agent.findById(other.id)));
        }
    }

    // --- how the child's file is found, and how the tool describes the argument ---

    @Test
    void aStoredFileIsFoundInTheWorkspaceASubagentShares() throws Exception {
        var picture = png(64, 48);
        var upload = upload(chat, "square.png", picture);
        var result = completed(spawn(chat, NO_FILE_TOOLS, spawnOf(TASK, List.of(upload.uuid))));

        var childs = attachmentsOf(firstUserMessage(childConversation(result))).getFirst();

        assertEquals(workspace().resolve("attachments/" + childConversation(result) + "/" + childs.uuid + ".png"),
                AttachmentService.resolveOnDisk(childs));
        assertArrayEquals(picture, Files.readAllBytes(AttachmentService.resolveOnDisk(childs)));
        assertArrayEquals(picture, Files.readAllBytes(AttachmentService.resolveOnDisk(
                Tx.run(() -> MessageAttachment.findByUuid(upload.uuid)))));
    }

    @Test
    void theToolOffersTheArgumentAsAListOfStrings() {
        assertListOfStrings(field(new SubagentSpawnTool().parameters(), "attachments"));
    }

    @Test
    void theToolOffersEachBatchEntryAsAnObjectWithItsOwnFiles() {
        var tasks = field(new SubagentSpawnTool().parameters(), "tasks");
        var entry = (Map<?, ?>) tasks.get("items");

        assertEquals("array", tasks.get("type"));
        assertEquals("object", entry.get("type"));
        assertEquals(Set.of("task", "label", "attachments"), ((Map<?, ?>) entry.get("properties")).keySet());
        assertEquals(List.of("task"), entry.get("required"));
        assertEquals("string", field(entry, "task").get("type"));
        assertEquals("string", field(entry, "label").get("type"));
        assertListOfStrings(field(entry, "attachments"));
    }

    private static Map<?, ?> field(Map<?, ?> object, String name) {
        return (Map<?, ?>) ((Map<?, ?>) object.get("properties")).get(name);
    }

    private static void assertListOfStrings(Map<?, ?> field) {
        assertEquals("array", field.get("type"));
        assertEquals(Map.of("type", "string"), field.get("items"));
    }

    // --- the spawn ---

    private static String spawnOf(String task, List<String> attachments) {
        return GsonHolder.GSON.toJson(Map.of("task", task, "attachments", attachments));
    }

    /** One {@code subagent_spawn} call in the owner's turn of {@code conversation}, offered {@code tools}; its result. */
    private String spawn(Conversation conversation, @Nullable Set<String> tools, String args) {
        return round(conversation, tools, true, args);
    }

    private String round(Conversation conversation, @Nullable Set<String> tools, boolean owners, String args) {
        return OwnerTagFixture.inChat(owners, conversation.id,
                () -> dispatch(conversation.id, new ConversationSink(conversation), tools, args));
    }

    /** A {@code subagent_spawn} call in a fire of a task made on {@code channel}, offered {@link #FILE_TOOLS}. */
    private String spawnInFire(String channel, String args) {
        var run = Tx.run(() -> {
            var task = new Task();
            task.agent = Agent.findById(parent.id);
            task.name = "jf1006-fire-" + UUID.randomUUID();
            task.type = Task.Type.CRON;
            task.cronExpression = "*/30 * * * *";
            task.originChannel = channel;
            task.save();
            var fire = new TaskRun();
            fire.task = task;
            fire.startedAt = AppClock.now();
            fire.save();
            return fire;
        });
        return DangerousActionGate.withFireOrigin(channel, run.id,
                () -> dispatch(null, new TaskRunSink(run), FILE_TOOLS, args));
    }

    private String dispatch(@Nullable Long conversationId, AgentExecutionSink sink, @Nullable Set<String> tools,
                            String args) {
        var messages = new ArrayList<ChatMessage>();
        ParallelToolExecutor.executeToolsParallel(
                List.of(new ToolCall("c-1", "function", new FunctionCall(SubagentSpawnTool.TOOL_NAME, args))), parent,
                conversationId, messages, null, null, null, new AtomicBoolean(false), sink, tools);
        return String.valueOf(messages.getLast().content());
    }

    private static String undeliverable(String file, String why) {
        return "Error: attachment '" + file + "' cannot be delivered: " + why + ". No subagent was started.";
    }

    private void assertRefused(String file, String why, Set<String> tools) {
        assertEquals(undeliverable(file, why), spawn(chat, tools, spawnOf(TASK, List.of(file))));
        assertNothingStarted();
    }

    private static JsonObject completed(String result) {
        assertTrue(result.startsWith("{"), result);
        var json = JsonParser.parseString(result).getAsJsonObject();
        assertEquals("COMPLETED", json.get("status").getAsString(), result);
        return json;
    }

    private static Long childConversation(JsonObject result) {
        return Long.parseLong(result.get("conversation_id").getAsString());
    }

    private void assertNothingStarted() {
        assertEquals(0L, (long) Tx.run(() -> SubagentRun.count()), "no run was recorded");
        assertEquals(0L, (long) Tx.run(() -> Agent.count("parentAgent.id = ?1", parent.id)), "no child was created");
        assertEquals(List.of(), requests, "no model was called");
        assertEquals(List.of(), staged(), "no copy is left behind");
    }

    private static void awaitEveryRunEnded() {
        AwaitFixture.await().untilAsserted(() -> assertEquals(0L,
                (long) Tx.run(() -> SubagentRun.count("status = ?1", SubagentRun.Status.RUNNING))));
    }

    /**
     * Until the background child's announce is in the chat, the last row its end writes there: its run has left RUNNING
     * by then, and deleting the parent while that write is open waits for it, and fails past H2's lock timeout.
     */
    private void awaitAnnounce() {
        AwaitFixture.await().untilAsserted(() -> assertEquals(1L, (long) Tx.run(() -> Message.count(
                "conversation.id = ?1 and messageKind = ?2", chat.id, SubagentSpawnTool.MESSAGE_KIND_ANNOUNCE))));
    }

    // --- the models around the child ---

    /** The one model of this test's provider, which the parent and its children run on, taking what {@code takes} says. */
    private void listModelWith(String takes) {
        ConfigService.set("provider." + provider + ".models", """
                [{"id":"%s","contextWindow":100000,"maxTokens":4096,%s}]""".formatted(SEES, takes));
        ProviderRegistry.refresh();
    }

    /** Sets {@code key} until the test ends. */
    private void configure(String key, String value) {
        priorConfig.putIfAbsent(key, ConfigService.get(key));
        ConfigService.set(key, value);
    }

    /** OpenRouter, the cloud provider of the caption and transcription models, at {@code path} of this test's server. */
    private void openRouterAt(String path) {
        configure("provider.openrouter.baseUrl", "http://127.0.0.1:" + llmServer.getAddress().getPort() + path);
        configure("provider.openrouter.apiKey", "sk-test");
    }

    /** Has the test's server answer {@code path} with {@code json}, adding each request's body to {@code bodies}. */
    private void answer(String path, String json, List<String> bodies) {
        answer(path, json, bodies, () -> {});
    }

    /** {@link #answer} once the recording's row is committed, as an engine takes longer: only then can its text be saved. */
    private void transcribe(String path, String json, List<String> bodies) {
        answer(path, json, bodies, () -> AwaitFixture.await().untilAsserted(() -> assertEquals(1L, (long) Tx.run(
                () -> MessageAttachment.count("kind = ?1", MessageAttachment.KIND_AUDIO)))));
    }

    private void answer(String path, String json, List<String> bodies, Runnable first) {
        llmServer.createContext(path, (HttpExchange exchange) -> {
            first.run();
            bodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.ISO_8859_1));
            var reply = json.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, reply.length);
            exchange.getResponseBody().write(reply);
            exchange.close();
        });
    }

    // --- what the child was given ---

    /** The path in the workspace, which its model is shown, of the one file the child of {@code result} was given. */
    private static String childsFile(JsonObject result) {
        var files = attachmentsOf(firstUserMessage(childConversation(result)));
        assertEquals(1, files.size());
        var leaf = files.getFirst().storagePath.substring(files.getFirst().storagePath.lastIndexOf('/') + 1);
        return "attachments/" + childConversation(result) + "/" + leaf;
    }

    private static String transcribed(JsonObject result) {
        return "\n\n[Voice note transcription: " + TRANSCRIPT + " (the audio file \"note.wav\" is in your workspace at \""
                + childsFile(result) + "\" — manage it with the documents/filesystem tools, or use diarize_audio to identify "
                + "speakers or enroll this voice)]";
    }

    private static String captioned(String path) {
        return "\n\n[Image description: " + CAPTION + " (auto-generated — you cannot read the image contents directly, so "
                + "treat this description as your own observation of the image and answer from it; do not tell the user you "
                + "cannot see images. The file is in your workspace at \"" + path + "\", which you can move/copy/send with "
                + "the documents or filesystem tools)]";
    }

    /** The text of the request's first user message, its text parts joined; the turn's date and time come after it. */
    private static String textSent(JsonObject request) {
        var content = StreamSupport.stream(request.getAsJsonArray("messages").spliterator(), false)
                .map(JsonElement::getAsJsonObject)
                .filter(m -> MessageRole.USER.value.equals(m.get("role").getAsString()))
                .findFirst().orElseThrow().get("content");
        if (content.isJsonPrimitive()) return content.getAsString();
        return StreamSupport.stream(content.getAsJsonArray().spliterator(), false)
                .map(JsonElement::getAsJsonObject)
                .filter(p -> "text".equals(p.get("type").getAsString()))
                .map(p -> p.get("text").getAsString()).collect(Collectors.joining());
    }

    /** The path the request's first user message says its file is at. */
    private static String pathShown(JsonObject request) {
        var text = textSent(request);
        var path = Pattern.compile("in your workspace at \"([^\"]+)\"").matcher(text);
        assertTrue(path.find(), "the model is shown no path: " + text);
        return path.group(1);
    }

    private static List<String> audioSent(JsonObject request) {
        return parts(request).filter(p -> "input_audio".equals(p.get("type").getAsString()))
                .map(p -> p.getAsJsonObject("input_audio").get("data").getAsString()).toList();
    }

    /** The {@code video_url} of every whole clip in the request, in order. */
    private static List<String> clipsSent(JsonObject request) {
        return parts(request).filter(p -> "video_url".equals(p.get("type").getAsString()))
                .map(p -> p.getAsJsonObject("video_url").get("url").getAsString()).toList();
    }

    /** The {@code image_url} of every picture part in the request, in order. */
    private static List<String> picturesSent(JsonObject request) {
        return parts(request).filter(p -> "image_url".equals(p.get("type").getAsString()))
                .map(p -> p.getAsJsonObject("image_url").get("url").getAsString()).toList();
    }

    private static Stream<JsonObject> parts(JsonObject request) {
        return StreamSupport.stream(request.getAsJsonArray("messages").spliterator(), false)
                .map(m -> m.getAsJsonObject().get("content"))
                .filter(c -> c != null && c.isJsonArray())
                .flatMap(c -> StreamSupport.stream(c.getAsJsonArray().spliterator(), false))
                .map(JsonElement::getAsJsonObject);
    }

    private static Long firstUserMessage(Long conversationId) {
        return Tx.run(() -> {
            Message first = Message.find("conversation.id = ?1 and role = ?2 order by id", conversationId,
                    MessageRole.USER.value).first();
            return first.id;
        });
    }

    private static List<MessageAttachment> attachmentsOf(Long messageId) {
        return Tx.run(() -> MessageAttachment.find("message.id = ?1 order by id", messageId).fetch());
    }

    private static List<String> namesOf(Long conversationId) {
        return attachmentsOf(firstUserMessage(conversationId)).stream().map(a -> a.originalFilename).toList();
    }

    /** The names of the files each child was given, by its task. */
    private static Map<String, List<String>> filesByTask() {
        List<Long> children = Tx.run(() -> JPA.em().createQuery(
                "SELECT r.childConversation.id FROM SubagentRun r", Long.class).getResultList());
        return children.stream().collect(Collectors.toUnmodifiableMap(
                id -> Tx.run(() -> ((Message) Message.findById(firstUserMessage(id))).content),
                SubagentSpawnAttachmentsTest::namesOf));
    }

    private static byte[] bytesOf(String uuid) {
        return Tx.run(() -> AttachmentService.readBytes(MessageAttachment.findByUuid(uuid)));
    }

    private static int imageTokens(Long conversationId) {
        String usage = Tx.run(() -> {
            Message last = Message.find("conversation.id = ?1 and role = ?2 order by id desc", conversationId,
                    MessageRole.ASSISTANT.value).first();
            return last.usageJson;
        });
        var images = JsonParser.parseString(usage).getAsJsonObject().getAsJsonObject("lastPromptEstimate").get("images");
        return images == null ? 0 : images.getAsInt();
    }

    // --- the files ---

    private Conversation conversation(String channel, String peer) {
        return Tx.run(() -> ConversationService.create(Agent.findById(parent.id), channel, peer));
    }

    private Path workspace() {
        return AgentService.workspacePath(parent.name);
    }

    private Path stagingFolder() {
        return AgentService.acquireWorkspacePath(parent.name, "attachments/staging");
    }

    private List<String> staged() {
        return Files.isDirectory(stagingFolder()) ? filesIn(stagingFolder()) : List.of();
    }

    private static List<String> filesIn(Path folder) {
        try (var files = Files.list(folder)) {
            return files.map(f -> f.getFileName().toString()).sorted().toList();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private Path write(String path, byte[] bytes) throws IOException {
        var file = workspace().resolve(path);
        Files.createDirectories(file.getParent());
        return Files.write(file, bytes);
    }

    private AttachmentService.Input stage(String name, byte[] bytes) throws IOException {
        var uuid = UUID.randomUUID().toString();
        Files.createDirectories(stagingFolder());
        Files.write(stagingFolder().resolve(uuid + name.substring(name.lastIndexOf('.'))), bytes);
        return new AttachmentService.Input(uuid, name, null, bytes.length, MessageAttachment.KIND_FILE);
    }

    /** A file someone sent in {@code conversation}, as a turn saves one. */
    private MessageAttachment upload(Conversation conversation, String name, byte[] bytes) throws IOException {
        var input = stage(name, bytes);
        return Tx.run(() -> {
            ConversationService.appendUserMessage(Conversation.findById(conversation.id), "Here it is.", List.of(input));
            return MessageAttachment.findByUuid(input.attachmentId());
        });
    }

    private static byte[] png(int width, int height) throws IOException {
        var out = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB), "png", out);
        return out.toByteArray();
    }

    private static byte[] wav() throws IOException {
        var out = new ByteArrayOutputStream();
        var format = new AudioFormat(8000, 16, 1, true, false);
        AudioSystem.write(new AudioInputStream(new ByteArrayInputStream(new byte[1600]), format, 800),
                AudioFileFormat.Type.WAVE, out);
        return out.toByteArray();
    }

    /** A 4-second MP4 of ffmpeg's test pattern. */
    private static byte[] testPattern() throws Exception {
        var out = Files.createTempFile("jf1006-", ".mp4");
        try {
            var ffmpeg = new ProcessBuilder("ffmpeg", "-hide_banner", "-loglevel", "error", "-y", "-f", "lavfi", "-i",
                    "testsrc=duration=4:size=128x128:rate=5", "-pix_fmt", "yuv420p", out.toString())
                    .redirectErrorStream(true).start();
            try (var output = ffmpeg.getInputStream()) {
                output.readAllBytes();
            }
            assertTrue(ffmpeg.waitFor(Duration.ofSeconds(60)), "ffmpeg finished");
            assertEquals(0, ffmpeg.exitValue(), "ffmpeg made the clip");
            return Files.readAllBytes(out);
        } finally {
            Files.deleteIfExists(out);
        }
    }

    private static String dataUrl(String mime, byte[] bytes) {
        return "data:" + mime + ";base64," + Base64.getEncoder().encodeToString(bytes);
    }
}
