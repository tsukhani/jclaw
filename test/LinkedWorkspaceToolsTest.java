import agents.SkillLoader;
import agents.ToolContext;
import channels.TelegramOutboundPlanner;
import com.google.gson.JsonParser;
import jobs.DefaultConfigJob;
import mockwebserver3.MockResponse;
import mockwebserver3.MockWebServer;
import models.Agent;
import models.VideoGenerationJob;
import okhttp3.Interceptor;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.test.Fixtures;
import services.AtomicDirSwap;
import services.ConfigService;
import services.ConversationService;
import services.EventLogger;
import services.SkillPromotionService;
import services.SkillSecrets;
import services.SkillSettings;
import services.WorkspaceFiles;
import services.secrets.SecretGrants;
import tools.GenerateAudioTool;
import tools.GenerateImageTool;
import tools.GenerateVideoTool;
import tools.GeneratedMediaFile;
import tools.ShellExecTool;
import tools.WebFetchTool;
import tools.WebScrapeTool;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * What needs the workspace of an agent JClaw refuses to open, outside its file tools and its turn (JF-1568): each says why
 * it does not happen, or goes on without it, and nothing in the folder behind the link changes.
 */
class LinkedWorkspaceToolsTest extends TransactionalUnitTest {

    private static final String AGENT = "jf1568-agent";
    private static final String OTHER = "jf1568-other";
    private static final String PAGE = "<html><head><title>Long</title></head><body><article><p>"
            + "This page is about widgets and how they combine. ".repeat(1200) + "</p></article></body></html>";

    private LinkedWorkspaceFixture links;
    private Agent agent;
    private Path behind;

    @BeforeEach
    void setup() throws IOException {
        ShellSandboxDefaults.reset();
        Fixtures.deleteDatabase();
        ConfigService.clearCache();
        SkillLoader.clearCache();
        links = new LinkedWorkspaceFixture();
        agent = LinkedWorkspaceFixture.custom(AGENT);
        LinkedWorkspaceFixture.custom(OTHER);
        behind = LinkedWorkspaceFixture.holdingAKey(links.workspaces().resolve(OTHER));
        skillIn(behind, "their-skill");
    }

    @AfterEach
    void putBack() throws IOException {
        links.close();
        ShellSandboxDefaults.reset();
        ConfigService.clearCache();
        SkillLoader.clearCache();
    }

    private static void skillIn(Path workspace, String name) throws IOException {
        skillAt(workspace.resolve("skills").resolve(name));
    }

    private static void skillAt(Path folder) throws IOException {
        Files.writeString(Files.createDirectories(folder).resolve("SKILL.md"), """
                ---
                name: %s
                description: What the other agent does
                ---
                Do it.
                """.formatted(folder.getFileName()));
    }

    /** Puts the link in place, and gives the reason each refusal carries. */
    private String linked() throws IOException {
        return linked(AGENT);
    }

    private String linked(String name) throws IOException {
        SkillLoader.clearCache();
        return LinkedWorkspaceFixture.intoAnothers(links.link(name, behind), behind, OTHER);
    }

    private static List<String> warnings(Runnable body) {
        return EventLogger.captureForTest(body).stream().filter(event -> "WARN".equals(event.level()))
                .map(EventLogger.Captured::message).toList();
    }

    // ===== skills =====

    @Test
    void aSkillJClawShipsIsNotInstalledForTheMainAgentAndTheLogSaysWhy() throws IOException {
        ConfigService.set("shell.sandbox", "true");
        LinkedWorkspaceFixture.custom(Agent.MAIN_AGENT_NAME);
        var skill = "jf1568-" + UUID.randomUUID();
        var shipped = SkillLoader.globalSkillsPath().resolve(skill);
        try {
            skillAt(shipped);
            var reason = linked(Agent.MAIN_AGENT_NAME);
            var before = LinkedWorkspaceFixture.filesIn(behind);

            var warned = warnings(() -> DefaultConfigJob.seedSkillForMain(skill, "installed"));

            assertEquals(List.of("Failed to install the %s skill for main: WorkspaceRefusedException: %s"
                    .formatted(skill, reason)), warned);
            assertEquals(before, LinkedWorkspaceFixture.filesIn(behind));
        } finally {
            AtomicDirSwap.deleteRecursive(shipped);
        }
    }

    @Test
    void theOtherAgentsSkillCreatorDoesNotLetThisAgentPromote() throws IOException {
        skillIn(behind, SkillPromotionService.SKILL_CREATOR_NAME);
        linked();

        assertTrue(SkillPromotionService.hasSkillCreatorCapability(Agent.findByName(OTHER)));
        assertFalse(SkillPromotionService.hasSkillCreatorCapability(agent));
    }

    @Test
    void theSkillsEveryOtherAgentHoldsAreStillFound() throws IOException {
        linked();
        skillIn(links.workspaces().resolve(LinkedWorkspaceFixture.custom("jf1568-third").name), "third-skill");

        assertTrue(SkillPromotionService.heldByAnyAgent("their-skill"));
        assertTrue(SkillPromotionService.heldByAnyAgent("third-skill"));
        assertFalse(SkillPromotionService.heldByAnyAgent("no-such-skill"));
    }

    @Test
    void aCommandGetsNoSecretAndNoSettingOfItsSkills() throws IOException {
        var own = links.workspaces().resolve(AGENT);
        skillIn(own, "their-skill");
        SkillLoader.clearCache();
        SkillSecrets.put(agent, "their-skill", "API_KEY", "value", List.of("api.example.com"));
        SkillSettings.put(agent, "their-skill", "SITE_URL", "https://site.example.org");
        var command = "echo $API_KEY $SITE_URL";
        assertTrue(SecretGrants.namesSecrets(agent, command, own));
        assertEquals(Map.of("SITE_URL", "https://site.example.org"), SecretGrants.settingsFor(agent, command, own));

        linked();

        assertFalse(SecretGrants.namesSecrets(agent, command, own));
        assertEquals(Map.of(), SecretGrants.settingsFor(agent, command, own));
    }

    // ===== tools =====

    @Test
    void aPictureOrAClipIsRefusedBeforeTheProviderIsAskedForIt() throws IOException {
        try (var provider = new MockWebServer()) {
            provider.enqueue(new MockResponse.Builder().code(500).build());
            provider.start();
            ConfigService.set("provider.replicate.baseUrl", provider.url("/").toString());
            ConfigService.set("provider.replicate.apiKey", "test-key");
            ConfigService.set("imagegen.provider", "replicate");
            ConfigService.set("videogen.provider", "replicate");
            var reason = linked();
            var args = """
                    {"prompt":"a lighthouse"}""";

            for (var tool : List.of(new GenerateImageTool(), new GenerateVideoTool())) {
                assertEquals(reason, assertThrows(WorkspaceFiles.WorkspaceRefusedException.class,
                        () -> tool.executeRich(args, agent)).getMessage(), tool.name());
            }

            assertEquals(0, provider.getRequestCount());
            assertEquals(0, VideoGenerationJob.count());
        } finally {
            for (var key : List.of("provider.replicate.baseUrl", "provider.replicate.apiKey", "imagegen.provider",
                    "videogen.provider")) {
                ConfigService.delete(key);
            }
        }
    }

    @Test
    void speechIsRefusedBeforeItIsMadeAndAFileMadeAnywayIsNotSaved() throws IOException {
        var reason = linked();
        var before = LinkedWorkspaceFixture.filesIn(behind);

        var tool = new GenerateAudioTool();
        byte[] wav = {1};

        assertEquals(reason, assertThrows(WorkspaceFiles.WorkspaceRefusedException.class, () -> tool.executeRich("""
                {"text":"hello"}""", agent)).getMessage());
        assertEquals(reason, assertThrows(IllegalArgumentException.class,
                () -> GeneratedMediaFile.write(AGENT, "reply.wav", wav)).getMessage());
        assertEquals(before, LinkedWorkspaceFixture.filesIn(behind));
    }

    @Test
    void aSubagentIsNotGivenAFileFromBehindTheLink() throws Exception {
        var reason = linked();
        var stage = Class.forName("tools.SubagentAttachments").getDeclaredMethod("stage", Agent.class, String.class, List.class);
        stage.setAccessible(true);
        var offeringFiles = new ToolContext.Scope(null, null, null, null, null, null, null, Set.of("filesystem"));

        var staged = ToolContext.withScope(offeringFiles, () -> {
            try {
                return stage.invoke(null, agent, "Read it.", List.of("key.txt"));
            } catch (ReflectiveOperationException e) {
                throw new AssertionError(e);
            }
        });

        var error = staged.getClass().getDeclaredMethod("error");
        error.setAccessible(true);
        assertEquals("Error: attachment 'key.txt' cannot be delivered: reading it failed: " + reason
                + ". No subagent was started.", error.invoke(staged));
    }

    private static OkHttpClient servingThePage() {
        Interceptor page = chain -> new Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200)
                .message("OK").addHeader("Content-Type", "text/html")
                .body(ResponseBody.create(PAGE, MediaType.parse("text/html"))).build();
        return new OkHttpClient.Builder().addInterceptor(page).build();
    }

    @Test
    void aPageTooLongToAnswerIsNotSavedAndTheModelReadsWhy() throws Exception {
        var client = WebFetchTool.class.getDeclaredField("CLIENT");
        client.setAccessible(true);
        var original = client.get(null);
        var reason = linked();
        var before = LinkedWorkspaceFixture.filesIn(behind);
        client.set(null, servingThePage());
        try {
            var warned = warnings(() -> assertEquals(("Error: the HTML (%d characters from https://site.test/) could not be"
                            + " saved to workspace file 'site.test-5186199e.html': %s.").formatted(PAGE.length(), reason),
                    new WebFetchTool().execute("""
                            {"url":"https://site.test/","mode":"html"}""", agent)));

            assertEquals(List.of("site.test-5186199e.html was not written: " + reason), warned);
        } finally {
            client.set(null, original);
        }
        assertEquals(before, LinkedWorkspaceFixture.filesIn(behind));
    }

    @Test
    void aSavedCrawlKeepsItsPagesInTheAnswerAndSaysWhyThereIsNoFile() throws Exception {
        var reason = linked();
        var before = LinkedWorkspaceFixture.filesIn(behind);
        var swap = new ScrapeClientSwap();
        swap.install(servingThePage());
        try {
            var answer = new WebScrapeTool().execute("""
                    {"url":"https://site.test/","maxDepth":0,"format":"markdown","save":true}""", agent);

            assertTrue(answer.lines().anyMatch(line -> line.startsWith("Not saved: workspace file 'scrape-site.test-")
                    && line.endsWith(".md' could not be written: " + reason + ".")), answer);
            assertTrue(answer.contains("widgets and how they combine"), answer);
        } finally {
            swap.restore();
        }
        assertEquals(before, LinkedWorkspaceFixture.filesIn(behind));
    }

    @Test
    void aFileALinkInTheAnswerNamesIsNotSentToTelegramAndTheLogSaysWhy() throws IOException {
        Files.writeString(links.workspaces().resolve(AGENT).resolve("key.txt"), "mine");
        assertEquals(1, filesSent().size(), "sent while the workspace opens");
        var reason = linked();

        var warned = warnings(() -> assertEquals(List.of(), filesSent()));

        assertEquals(List.of("File not delivered: key.txt: " + reason), warned);
    }

    private static List<TelegramOutboundPlanner.Segment> filesSent() {
        return TelegramOutboundPlanner.plan("Here it is: [key.txt](key.txt)", AGENT).stream()
                .filter(TelegramOutboundPlanner.FileSegment.class::isInstance).toList();
    }

    /** Its files stay refused there all the same: they are JClaw's to open, and the fence holds only its shell. */
    @Test
    void theMainAgentsShellRunsThereForItsOwnerAndNotForAGuestWhereOnlyUntrustedTurnsAreConfined() throws IOException {
        ConfigService.set("shell.sandbox", "untrusted");
        ConfigService.set("shell.allowlist", "cat");
        var main = LinkedWorkspaceFixture.custom(Agent.MAIN_AGENT_NAME);
        linked(Agent.MAIN_AGENT_NAME);

        assertEquals("jf1568-key", JsonParser.parseString(execFrom("web", main)).getAsJsonObject().get("output").getAsString());
        var refused = execFrom("telegram", main);

        assertFalse(refused.contains("jf1568-key"), refused);
        assertTrue(refused.contains(", the agent's workspace, leads through a link into " + behind
                + ", the workspace of the agent " + OTHER), refused);
    }

    private static String execFrom(String channel, Agent main) {
        var conversation = ConversationService.create(main, channel, "peer");
        return ToolContext.withConversation(conversation.id, () -> new ShellExecTool().execute("""
                {"command":"cat key.txt"}""", main));
    }
}
