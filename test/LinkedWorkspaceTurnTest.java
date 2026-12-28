import agents.AgentRunner;
import agents.GeneratedAttachment;
import agents.SkillLoader;
import agents.SystemPromptAssembler;
import agents.ToolContext;
import agents.ToolRegistry;
import agents.VisionAudioAssembler;
import channels.PendingAttachment;
import channels.SlackFileDownloader;
import channels.SlackPendingFile;
import channels.TelegramFileDownloader;
import channels.WhatsAppInboundMessage;
import channels.WhatsAppMediaDownloader;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpServer;
import controllers.VoiceController;
import jobs.ToolRegistrationJob;
import jobs.WorkspaceOwnerNameJob;
import llm.LlmTypes.ChatMessage;
import llm.ProviderRegistry;
import models.Agent;
import models.Conversation;
import models.MessageAttachment;
import models.MessageRole;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.db.jpa.JPA;
import play.test.Fixtures;
import services.AgentService;
import services.AttachmentService;
import services.BackgroundProcesses;
import services.ConfigService;
import services.ConversationService;
import services.EventLogger;
import services.PersonaFileApprovals;
import services.Tx;
import services.WorkspaceFiles;
import services.voice.SpeechEngines;
import services.voice.VoiceTurnSpeaker;
import slash.Commands;
import tools.HarnessSandbox;
import tools.ShellExecTool;
import utils.AppClock;
import utils.CircuitBreakers;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * An agent whose workspace JClaw refuses to open still answers (JF-1568): what its turn, its channels and JClaw's own
 * upkeep need from that workspace is left out or fails with the reason, and nothing in the folder behind it changes.
 */
class LinkedWorkspaceTurnTest extends TransactionalUnitTest {

    private static final String AGENT = "jf1568-agent";
    private static final String OTHER = "jf1568-other";
    private static final String SOUL = "PERSONA_JF1568: answer in one word.";
    private static final byte[] PNG = {1, 2, 3};
    /** What the other agent keeps where a file of the linked one would be, and how a request would carry it. */
    private static final byte[] THEIRS = "THEIR_FILE".getBytes(StandardCharsets.UTF_8);
    private static final String THEIRS_SENT = Base64.getEncoder().withoutPadding().encodeToString(THEIRS);

    // Own provider name: breakers are keyed by provider in a process-global registry.
    private final String provider = "linked-" + UUID.randomUUID().toString().substring(0, 8);
    private final List<JsonObject> requests = new CopyOnWriteArrayList<>();
    private HttpServer llmServer;
    private LinkedWorkspaceFixture links;
    private Agent agent;
    private Path behind;

    @BeforeEach
    void setup() throws IOException {
        ShellSandboxDefaults.reset();
        Fixtures.deleteDatabase();
        SkillLoader.clearCache();
        links = new LinkedWorkspaceFixture();
        serveTheModel();
        agent = AgentService.create(AGENT, provider, "test-model");
        LinkedWorkspaceFixture.custom(OTHER);
        behind = LinkedWorkspaceFixture.holdingAKey(links.workspaces().resolve(OTHER));
        skillIn(behind);
    }

    @AfterEach
    void putBack() throws IOException {
        if (llmServer != null) llmServer.stop(0);
        for (var key : List.of("baseUrl", "apiKey", "models")) ConfigService.delete("provider." + provider + "." + key);
        ProviderRegistry.refresh();
        CircuitBreakers.remove(provider);
        links.close();
        ShellSandboxDefaults.reset();
        SkillLoader.clearCache();
        new ToolRegistrationJob().doJob();
    }

    /** Answers a first request with a read of a workspace file, and one that carries its result with "done". */
    private void serveTheModel() throws IOException {
        llmServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        llmServer.createContext("/chat/completions", exchange -> {
            var request = JsonParser.parseString(new String(exchange.getRequestBody().readAllBytes(),
                    StandardCharsets.UTF_8)).getAsJsonObject();
            requests.add(request);
            LlmReplyFixture.send(exchange, lastOf(request).get("role").getAsString().equals("tool") ? """
                    {"choices":[{"index":0,"message":{"role":"assistant","content":"done"},"finish_reason":"stop"}],
                     "usage":{"prompt_tokens":10,"completion_tokens":5}}""" : """
                    {"choices":[{"index":0,"message":{"role":"assistant","content":"","tool_calls":[{"id":"call_1",
                     "type":"function","function":{"name":"filesystem",
                     "arguments":"{\\"action\\":\\"readFile\\",\\"path\\":\\"key.txt\\"}"}}]},"finish_reason":"tool_calls"}],
                     "usage":{"prompt_tokens":10,"completion_tokens":5}}""");
        });
        llmServer.start();
        ConfigService.set("provider." + provider + ".baseUrl", "http://127.0.0.1:" + llmServer.getAddress().getPort());
        ConfigService.set("provider." + provider + ".apiKey", "sk-test");
        ConfigService.set("provider." + provider + ".models", """
                [{"id":"test-model","name":"Test","contextWindow":100000,"maxTokens":4096,"supportsVision":true,
                  "supportsAudio":true,"supportsVideo":true}]""");
        ProviderRegistry.refresh();
    }

    private static JsonObject lastOf(JsonObject request) {
        var messages = request.getAsJsonArray("messages");
        return messages.get(messages.size() - 1).getAsJsonObject();
    }

    private static void skillIn(Path workspace) throws IOException {
        Files.writeString(Files.createDirectories(workspace.resolve("skills/their-skill")).resolve("SKILL.md"), """
                ---
                name: their-skill
                description: What the other agent does
                ---
                Do it.
                """);
    }

    /** Puts the link in place, and gives the reason each refusal carries. */
    private String linked() throws IOException {
        SkillLoader.clearCache();
        return LinkedWorkspaceFixture.intoAnothers(links.link(AGENT, behind), behind, OTHER);
    }

    private static String answerTo(Agent agent, Conversation conversation) throws InterruptedException {
        var answer = new AtomicReference<String>();
        var agentId = agent.id;
        var conversationId = conversation.id;
        var turn = Thread.ofVirtual().start(() -> answer.set(AgentRunner.run(
                Tx.run(() -> Agent.<Agent>findById(agentId)),
                Tx.run(() -> ConversationService.findById(conversationId)), "Read key.txt").response()));
        turn.join(30_000);
        assertFalse(turn.isAlive(), "the turn ends");
        return answer.get();
    }

    private static MessageAttachment pictureIn(Conversation conversation, Agent agent) {
        var message = ConversationService.appendMessage(conversation, MessageRole.USER, "look", null, null, null);
        return AttachmentService.persistGeneratedImage(agent, message, PNG, "image/png", "{}");
    }

    /** A file of the other agent's at the path {@code saved} has in the workspace: its conversation may have the same number. */
    private void theirsInPlaceOf(MessageAttachment saved) throws IOException {
        var place = behind.resolve(Path.of(AGENT).relativize(Path.of(saved.storagePath)));
        Files.createDirectories(place.getParent());
        Files.write(place, THEIRS);
    }

    @Test
    void theTurnAnswersWithTheApprovedPersonaAndTheModelIsToldWhyItsFileDidNotOpen() throws Exception {
        WorkspaceFiles.writeWorkspaceFile(AGENT, "SOUL.md", SOUL);
        var conversation = ConversationService.create(agent, "web", "admin");
        pictureIn(conversation, agent);
        Files.writeString(behind.resolve("SOUL.md"), "THEIR_PERSONA");
        var reason = linked();
        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();

        assertEquals("done", answerTo(agent, conversation));

        assertEquals(2, requests.size());
        var prompt = requests.getFirst().getAsJsonArray("messages").get(0).toString();
        assertTrue(prompt.contains(SOUL), prompt);
        assertFalse(prompt.contains("THEIR_PERSONA"), prompt);
        assertFalse(prompt.contains("wait for the operator's approval"), prompt);
        assertFalse(prompt.contains("their-skill"), prompt);
        var result = lastOf(requests.getLast()).get("content").getAsString();
        assertTrue(result.startsWith("Error: " + reason + ".\n"), result);
    }

    /** One the model hears and one it watches, each of an earlier message. */
    @Test
    void theTurnAnswersWithoutAnEarlierRecordingAndClip() throws Exception {
        var conversation = ConversationService.create(agent, "web", "admin");
        var message = ConversationService.appendMessage(conversation, MessageRole.USER, "listen, then watch", null, null, null);
        for (var saved : List.of(
                AttachmentService.persistGeneratedAttachment(agent, message, new byte[] {4, 5, 6}, "audio/mpeg", null, "said.mp3"),
                AttachmentService.persistGeneratedAttachment(agent, message, new byte[] {7, 8, 9}, "video/mp4", null, "seen.mp4"))) {
            theirsInPlaceOf(saved);
        }
        assertTrue(VisionAudioAssembler.userMessageFor(message, true, true).content().toString().contains("input_audio"),
                "the model is sent the recording while the workspace opens");
        linked();
        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();

        assertEquals("done", answerTo(agent, conversation));

        var earlier = requests.getFirst().getAsJsonArray("messages").get(1).toString();
        assertTrue(earlier.contains("listen, then watch"), earlier);
        assertTrue(earlier.contains("could not be interpreted"), earlier);
        assertFalse(earlier.contains("input_audio"), earlier);
        assertFalse(earlier.contains("video_url"), earlier);
        assertFalse(requests.toString().contains(THEIRS_SENT), "the other agent's files are not sent");
    }

    @Test
    void itsSkillsAreLeftOutAndEveryOtherAgentKeepsItsOwn() throws IOException {
        var reason = linked();

        var logged = EventLogger.captureForTest(() -> assertEquals(List.of(), SkillLoader.loadSkills(AGENT)));

        assertEquals(List.of("The agent answers without its skills and files: " + reason), warnings(logged));
        assertEquals(List.of("their-skill"), SkillLoader.loadSkills(OTHER).stream().map(SkillLoader.SkillInfo::name).toList());
        Files.delete(links.workspaces().resolve(AGENT));
        skillIn(links.workspaces().resolve(AGENT));
        SkillLoader.clearCache();
        assertEquals(1, SkillLoader.loadSkills(AGENT).size(), "once the link is a real folder");
    }

    private static List<String> warnings(List<EventLogger.Captured> logged) {
        return logged.stream().filter(event -> "WARN".equals(event.level())).map(EventLogger.Captured::message).toList();
    }

    @Test
    void theOwnersNameIsNotWrittenBehindTheLinkAndEveryOtherAgentStillGetsIt() throws IOException {
        var third = links.workspaces().resolve(LinkedWorkspaceFixture.custom("jf1568-third").name);
        Files.writeString(third.resolve("USER.md"), "# User\n");
        Files.writeString(behind.resolve("USER.md"), "# User\nName: Sam\n");
        var reason = linked();

        var logged = EventLogger.captureForTest(() -> {
            WorkspaceFiles.setOwnerName(AGENT, "Priya");
            WorkspaceOwnerNameJob.addToEveryWorkspace();
        });

        var skipped = "USER.md and BOOTSTRAP.md were not updated: " + reason;
        assertEquals(List.of(skipped, skipped), warnings(logged));
        assertEquals("# User\nName: Sam\n", Files.readString(behind.resolve("USER.md")));
        assertEquals("# User\n\nName:\n", Files.readString(third.resolve("USER.md")));
    }

    /** An agent older than approvals: what is behind the link is never approved as its own, and its own files are later. */
    @Test
    void aPersonaNotYetApprovedWaitsUntilTheWorkspaceOpens() throws IOException {
        var old = new Agent();
        old.name = "jf1568-old";
        old.modelProvider = provider;
        old.modelId = "test-model";
        old.save();
        Files.writeString(behind.resolve("SOUL.md"), "THEIR_PERSONA");
        var link = links.link(old.name, behind);

        assertNull(PersonaFileApprovals.promptText(old.name, "SOUL.md"));
        assertEquals(LinkedWorkspaceFixture.intoAnothers(link, behind, OTHER),
                assertThrows(WorkspaceFiles.WorkspaceRefusedException.class,
                        () -> PersonaFileApprovals.textOnDisk(old, "SOUL.md")).getMessage());
        Files.delete(link);
        Files.writeString(Files.createDirectory(link).resolve("SOUL.md"), SOUL);

        assertEquals(SOUL, PersonaFileApprovals.promptText(old.name, "SOUL.md"));
    }

    /** The Main Agent before JClaw has made its row: nothing was approved for it, so its files are read as they stand. */
    @Test
    void thePersonaOfAMainAgentWithNoRowIsNotReadBehindTheLink() throws IOException {
        Files.writeString(behind.resolve("SOUL.md"), "THEIR_PERSONA");
        linkedMain("false");
        assertEquals("THEIR_PERSONA", PersonaFileApprovals.promptText(Agent.MAIN_AGENT_NAME, "SOUL.md"), "not refused");

        linkedMain("true");

        assertNull(PersonaFileApprovals.promptText(Agent.MAIN_AGENT_NAME, "SOUL.md"));
    }

    private void serveATelegramFile() {
        llmServer.createContext("/botTOKEN/getFile", exchange -> {
            var body = "{\"ok\":true,\"result\":{\"file_id\":\"FID\",\"file_path\":\"photos/1.jpg\",\"file_size\":3}}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        llmServer.createContext("/file/botTOKEN/photos/1.jpg", exchange -> {
            exchange.sendResponseHeaders(200, PNG.length);
            exchange.getResponseBody().write(PNG);
            exchange.close();
        });
    }

    private TelegramFileDownloader.Result telegramFileFor(String agentName) {
        var api = "http://127.0.0.1:" + llmServer.getAddress().getPort();
        return TelegramFileDownloader.download("TOKEN",
                new PendingAttachment("FID", "photo.jpg", "image/jpeg", 3, MessageAttachment.KIND_IMAGE), agentName,
                api + "/botTOKEN", api + "/file/botTOKEN");
    }

    @Test
    void aFileSentOnAChannelFailsWithTheReasonAndNothingIsSaved() throws IOException {
        serveATelegramFile();
        llmServer.createContext("/wa/1001", exchange -> {
            var body = "{\"url\":\"https://mmg.whatsapp.net/d/abc.enc\",\"mime_type\":\"image/jpeg\",\"id\":\"1001\"}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        var reason = linked();
        var before = LinkedWorkspaceFixture.filesIn(behind);
        var api = "http://127.0.0.1:" + llmServer.getAddress().getPort();

        assertEquals(new TelegramFileDownloader.DownloadFailed("Failed to create staging dir: " + reason),
                telegramFileFor(AGENT));
        assertEquals(new SlackFileDownloader.DownloadFailed("Failed to create staging dir: " + reason),
                SlackFileDownloader.download("xoxb-t", new SlackPendingFile("F1", "https://files.slack.com/files-pri/T1/F1/photo.png",
                        "photo.png", "image/png", 3, null), AGENT));
        var logged = EventLogger.captureForTest(() -> assertNull(WhatsAppMediaDownloader.downloadOne("tok",
                new WhatsAppInboundMessage.PendingMedia("1001", "image/jpeg", 0L, null, false), AGENT, api + "/wa/")));
        assertEquals(List.of("Cloud-API media staging dir failed: " + reason), warnings(logged));
        assertEquals(before, LinkedWorkspaceFixture.filesIn(behind));
    }

    /** Its bytes come over the session itself, so only the save is left to fail. */
    @Test
    void aFileOfALinkedWhatsAppIsNotSavedAndTheLogSaysWhy() throws Exception {
        var stage = WhatsAppMediaDownloader.class.getDeclaredMethod("stage", byte[].class,
                WhatsAppInboundMessage.PendingMedia.class, String.class);
        stage.setAccessible(true);
        var reason = linked();
        var before = LinkedWorkspaceFixture.filesIn(behind);
        var picture = new WhatsAppInboundMessage.PendingMedia("WA1", "image/jpeg", 3L, null, false);
        var staged = new AtomicReference<Object>();

        var logged = EventLogger.captureForTest(() -> {
            try {
                staged.set(stage.invoke(null, PNG, picture, AGENT));
            } catch (ReflectiveOperationException e) {
                throw new AssertionError(e);
            }
        });

        assertNull(staged.get());
        assertEquals(List.of("Failed to stage WhatsApp-Web media WA1: " + reason), warnings(logged));
        assertEquals(before, LinkedWorkspaceFixture.filesIn(behind));
    }

    @Test
    void aPictureOfAnEarlierMessageIsLeftOutAndItsTextIsKept() throws IOException {
        var picture = pictureIn(ConversationService.create(agent, "web", "admin"), agent);
        theirsInPlaceOf(picture);
        linked();

        var parts = VisionAudioAssembler.userMessageFor(picture.message, true, true).content().toString();

        assertTrue(parts.contains("look"), parts);
        assertFalse(parts.contains("image_url"), parts);
        assertFalse(parts.contains(THEIRS_SENT), parts);
    }

    /** For a model that views no pictures another model describes each one, and it would be sent the file. */
    @Test
    void aPictureOfAnEarlierMessageIsDescribedByNoOtherModel() throws IOException {
        var picture = pictureIn(ConversationService.create(agent, "web", "admin"), agent);
        theirsInPlaceOf(picture);
        var reason = linked();
        ConfigService.set("provider.ollama-local.baseUrl", "http://127.0.0.1:" + llmServer.getAddress().getPort());
        ConfigService.set("caption.provider", "ollama-local");
        ConfigService.set("caption.model", "eyes");
        var seen = VisionAudioAssembler.userMessageFor(picture.message, true, false);
        var described = new AtomicReference<List<ChatMessage>>();
        try {
            var logged = EventLogger.captureForTest(() -> described.set(VisionAudioAssembler.applyCaptionsForCapability(
                    List.of(seen), List.of(new VisionAudioAssembler.ImageBearer(0, picture.message.id, List.of(picture.id))),
                    false, true)));

            assertEquals(List.of("Captioning skipped for attachment %d: %s".formatted(picture.id, reason)), warnings(logged));
        } finally {
            for (var key : List.of("provider.ollama-local.baseUrl", "caption.provider", "caption.model")) {
                ConfigService.delete(key);
            }
        }
        assertEquals(List.of(), requests);
        assertNull(MessageAttachment.<MessageAttachment>findById(picture.id).caption);
        assertEquals(List.of(seen), described.get());
    }

    /** The overlay hears back what the recording was made into, and the turn goes to the model with that. */
    @Test
    void whatIsSaidInVoiceModeIsNotSavedAndGoesToTheModelAsText() throws Exception {
        linked();
        var before = LinkedWorkspaceFixture.filesIn(behind);
        var resolve = VoiceController.class.getDeclaredMethod("resolveInput", Agent.class, SpeechEngines.Transcriber.class,
                byte[].class, boolean.class, AtomicBoolean.class, int.class, VoiceTurnSpeaker.Sink.class);
        resolve.setAccessible(true);
        var frames = new ArrayList<Map<String, Object>>();
        SpeechEngines.Transcriber transcriber = wav -> "what time is it, asked in %d byte".formatted(wav.length);

        var input = (Optional<?>) resolve.invoke(null, agent, transcriber, new byte[] {1}, true, new AtomicBoolean(), 7,
                sinkInto(frames));

        var heard = Map.<String, Object>of("type", "transcript", "turn", 7, "text", "what time is it, asked in 1 byte");
        assertEquals(List.of(heard), frames);
        assertEquals("what time is it, asked in 1 byte", partOf(input.orElseThrow(), "userMessage"));
        assertEquals(List.of(), partOf(input.orElseThrow(), "attachments"));
        assertEquals(before, LinkedWorkspaceFixture.filesIn(behind));
    }

    private static Object partOf(Object input, String name) throws ReflectiveOperationException {
        var part = input.getClass().getDeclaredMethod(name);
        part.setAccessible(true);
        return part.invoke(input);
    }

    private static VoiceTurnSpeaker.Sink sinkInto(List<Map<String, Object>> frames) {
        return new VoiceTurnSpeaker.Sink() {
            @Override public boolean isOpen() { return true; }
            @Override public void send(Map<String, Object> frame) { frames.add(frame); }
        };
    }

    /** The turn saves a generated file as it commits the call, so the refusal has to come before that. */
    @Test
    void aFileAToolMadeIsAnErrorTheModelReads() throws IOException {
        ToolRegistry.publish(List.of(new ToolRegistry.Tool() {
            @Override public String name() { return "jf1568_picture"; }
            @Override public String description() { return "makes a picture"; }
            @Override public Map<String, Object> parameters() { return Map.of("type", "object", "properties", Map.of()); }
            @Override public String execute(String argsJson, Agent agent) { throw new AssertionError("executeRich runs"); }
            @Override public ToolRegistry.ToolResult executeRich(String argsJson, Agent agent) {
                return new ToolRegistry.ToolResult("made", null, List.of(new GeneratedAttachment(PNG, "image/png", null)), null);
            }
        }));
        assertEquals("made", ToolRegistry.executeRich("jf1568_picture", "{}", agent, null).text());
        var reason = linked();

        var refused = ToolRegistry.executeRich("jf1568_picture", "{}", agent, null);

        assertTrue(refused.text().startsWith("Error: " + reason + ".\n"), refused.text());
        assertEquals(List.of(), refused.attachments());
    }

    @Test
    void aSideConversationSaysWhyItDidNotStart() throws IOException {
        var conversation = ConversationService.create(agent, "web", "admin");
        pictureIn(conversation, agent);
        var reason = linked();

        var answer = Commands.execute(Commands.Command.SIDE, agent, "web", "admin", conversation, "a question");

        assertEquals("The side conversation did not start: " + reason + ".", answer.responseText());
        assertEquals(1, Conversation.count());
    }

    /** The list and the sweep go over every agent, so neither may stop at this one. */
    @Test
    void whatAnotherAgentLeftRunningIsStillListedAndSwept() throws IOException {
        HarnessSandbox.setCustomAgentOverrideForTest(HarnessSandbox.CustomAgentOverride.PASSTHROUGH);
        ConfigService.set("shell.allowlist", "echo,sleep");
        var third = LinkedWorkspaceFixture.custom("jf1568-third");
        ShellExecTool.callWithSentinelGraceForTest(Duration.ofMillis(50), () -> ToolContext.withScope(1L, null,
                () -> new ShellExecTool().execute("{\"command\":\"sleep 4790 & echo started\"}", third)));
        linked();
        var agents = List.of(agent, third);
        try {
            AwaitFixture.await().untilAsserted(() -> assertEquals(List.of("jf1568-third"), namesOfRunning(agents)));

            var later = AppClock.now().plus(Duration.ofDays(2));
            AppClock.runWith(Clock.fixed(later, ZoneOffset.UTC), () -> BackgroundProcesses.sweep(agents));

            AwaitFixture.await().untilAsserted(() -> assertEquals(List.of(), namesOfRunning(agents)));
        } finally {
            BackgroundProcesses.stopAll(BackgroundProcesses.workspaceOf(third.name));
        }
    }

    private static List<String> namesOfRunning(List<Agent> agents) {
        return BackgroundProcesses.list(agents).stream().filter(entry -> entry.command().endsWith("sleep 4790"))
                .map(BackgroundProcesses.Entry::agentName).toList();
    }

    /** Before each start of JClaw the Main Agent's folder is filled in, and a refusal there must not stop the start. */
    @Test
    void theMainAgentIsStillMadeWhereItsWorkspaceIsRefused() throws IOException {
        ConfigService.set("shell.sandbox", "true");
        var reason = LinkedWorkspaceFixture.intoAnothers(links.link(Agent.MAIN_AGENT_NAME, behind), behind, OTHER);
        var before = LinkedWorkspaceFixture.filesIn(behind);

        var logged = EventLogger.captureForTest(() -> WorkspaceFiles.createWorkspace(Agent.MAIN_AGENT_NAME));

        assertEquals(List.of("Failed to create workspace for agent main: " + reason),
                logged.stream().filter(event -> "ERROR".equals(event.level())).map(EventLogger.Captured::message).toList());
        assertEquals(before, LinkedWorkspaceFixture.filesIn(behind));
    }

    /** JClaw works for a guest outside a tool call too, where nothing says for whom, so whoever asks is refused. */
    @Test
    void theMainAgentIsRefusedWhoeverAsksWhereOnlyUntrustedTurnsAreConfined() throws IOException {
        var reason = linkedMain("untrusted");

        assertEquals(reason, WorkspaceFiles.workspaceRefusal(Agent.MAIN_AGENT_NAME), "outside a tool call");
        assertEquals(reason, refusalInACallFrom("web"));
        assertEquals(reason, refusalInACallFrom("telegram"));
    }

    @Test
    void aGuestOfTheMainAgentIsAnsweredWithoutTheOtherAgentsFilesAndSavesNothingThere() throws IOException {
        Files.writeString(behind.resolve("SOUL.md"), "THEIR_PERSONA");
        var main = AgentService.create(Agent.MAIN_AGENT_NAME, provider, "test-model");
        var reason = linkedMain("untrusted");
        var before = LinkedWorkspaceFixture.filesIn(behind);

        var prompt = SystemPromptAssembler.assemble(main, "Hi", null, "telegram", null,
                ConversationService.create(main, "telegram", "guest")).systemPrompt();

        assertFalse(prompt.contains("their-skill"), prompt);
        assertFalse(prompt.contains("wait for the operator's approval"), prompt);
        serveATelegramFile();
        assertEquals(new TelegramFileDownloader.DownloadFailed("Failed to create staging dir: " + reason),
                telegramFileFor(Agent.MAIN_AGENT_NAME));
        assertEquals(before, LinkedWorkspaceFixture.filesIn(behind));
    }

    /** Text and skills read while the workspace was open are not given out once it is refused, nor the other way round. */
    @Test
    void whatWasReadBeforeTheAnswerChangedIsNotGivenOut() throws IOException {
        Files.writeString(behind.resolve("SOUL.md"), "THEIR_PERSONA");
        linkedMain("false");
        assertEquals("THEIR_PERSONA", WorkspaceFiles.readWorkspaceFile(Agent.MAIN_AGENT_NAME, "SOUL.md"));
        assertEquals(List.of("their-skill"), skillsOfMain());

        var reason = linkedMain("true");

        assertEquals(reason, assertThrows(WorkspaceFiles.WorkspaceRefusedException.class,
                () -> WorkspaceFiles.readWorkspaceFile(Agent.MAIN_AGENT_NAME, "SOUL.md")).getMessage());
        assertEquals(List.of(), skillsOfMain());
        ConfigService.set("shell.sandbox", "false");
        assertEquals(List.of("their-skill"), skillsOfMain());
    }

    private static List<String> skillsOfMain() {
        return SkillLoader.loadSkills(Agent.MAIN_AGENT_NAME).stream().map(SkillLoader.SkillInfo::name).toList();
    }

    /** Links the Main Agent's workspace under {@code sandbox}, and gives the reason a refusal carries. */
    private String linkedMain(String sandbox) throws IOException {
        ConfigService.set("shell.sandbox", sandbox);
        return LinkedWorkspaceFixture.intoAnothers(links.link(Agent.MAIN_AGENT_NAME, behind), behind, OTHER);
    }

    private String refusalInACallFrom(String channel) {
        var conversation = ConversationService.create(agent, channel, "peer");
        return ToolContext.withConversation(conversation.id,
                () -> WorkspaceFiles.workspaceRefusal(Agent.MAIN_AGENT_NAME));
    }
}
