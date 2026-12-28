import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import models.Agent;
import models.Conversation;
import models.MessageAttachment;
import models.MessageRole;
import models.ScrapeJob;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.mvc.Http;
import play.test.Fixtures;
import play.test.FunctionalTest;
import services.AgentService;
import services.AttachmentService;
import services.ConfigService;
import services.ConversationService;
import services.Tx;
import services.scrape.ScrapeJobService;
import services.scrape.ScrapeReason;
import services.scrape.ScrapeRung;
import tools.WebScrapeTool;
import tools.scrape.CrawlListener;
import tools.scrape.ScrapeJobRequest;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * What the pages show for an agent whose workspace JClaw refuses to open (JF-1568): each route that needs one of its files
 * answers why and what to change, and the operator still sees every agent and can rename or delete this one.
 */
class ApiLinkedWorkspaceTest extends FunctionalTest {

    private static final String AGENT = "jf1568-linked";
    private static final String OTHER = "jf1568-other";

    private LinkedWorkspaceFixture links;
    private Long id;
    private Long otherId;
    private String attachment;
    private Path behind;
    private String reason;

    @BeforeEach
    void setup() throws IOException {
        ShellSandboxDefaults.reset();
        Fixtures.deleteDatabase();
        links = new LinkedWorkspaceFixture();
        id = Tx.run(() -> LinkedWorkspaceFixture.custom(AGENT).id);
        otherId = Tx.run(() -> LinkedWorkspaceFixture.custom(OTHER).id);
        attachment = Tx.run(() -> {
            Agent agent = Agent.findById(id);
            var message = ConversationService.appendMessage(ConversationService.create(agent, "web", "admin"),
                    MessageRole.ASSISTANT, "a picture", null, null, null);
            return AttachmentService.persistGeneratedImage(agent, message, new byte[] {1, 2, 3}, "image/png", "{}").uuid;
        });
        AuthFixture.seedAdminPassword("changeme");
        assertIsOk(POST("/api/auth/login", "application/json",
                "{\"username\": \"admin\", \"password\": \"changeme\"}"));

        behind = LinkedWorkspaceFixture.holdingAKey(links.workspaces().resolve(OTHER));
        skillIn(behind, "their-skill");
        reason = LinkedWorkspaceFixture.intoAnothers(links.link(AGENT, behind), behind, OTHER) + ".";
    }

    @AfterEach
    void putBack() throws IOException {
        clearCookies();
        links.close();
        ShellSandboxDefaults.reset();
    }

    private static void skillIn(Path workspace, String name) throws IOException {
        Files.writeString(Files.createDirectories(workspace.resolve("skills").resolve(name)).resolve("SKILL.md"), """
                ---
                name: %s
                description: What the other agent does
                ---
                Do it.
                """.formatted(name));
    }

    private static JsonObject json(Http.Response response) {
        return JsonParser.parseString(getContent(response)).getAsJsonObject();
    }

    private void assertAnswersTheReason(String route, Http.Response response) {
        assertEquals(409, response.status.intValue(), route + ": " + getContent(response));
        var body = json(response);
        assertEquals("workspace_refused", body.get("code").getAsString(), route);
        assertEquals(reason, body.get("message").getAsString(), route);
    }

    @Test
    void everyRouteThatNeedsAFileOfTheAgentAnswersTheReason() throws IOException {
        assertEveryRouteAnswersTheReason();
    }

    @Test
    void everyRouteAnswersTheReasonWhereTheLinkLeadsOutOfTheWorkspacesFolder() throws IOException {
        behind = LinkedWorkspaceFixture.holdingAKey(links.folderIn("tmp/test-linked-files"));
        skillIn(behind, "their-skill");
        reason = LinkedWorkspaceFixture.outOrNowhere(links.link(AGENT, behind)) + ".";

        assertEveryRouteAnswersTheReason();
    }

    @Test
    void everyRouteAnswersTheReasonWhereTheLinkLeadsNowhere() throws IOException {
        var gone = links.workspaces().resolve("gone");
        reason = LinkedWorkspaceFixture.outOrNowhere(links.link(AGENT, gone)) + ".";

        assertEveryRouteAnswersTheReason();
        assertFalse(Files.exists(gone), "nothing is made where the link leads");
    }

    private void assertEveryRouteAnswersTheReason() throws IOException {
        var before = LinkedWorkspaceFixture.filesIn(behind);
        var agent = "/api/agents/" + id;
        var skill = agent + "/skills/their-skill";

        for (var route : List.of(agent + "/workspace/SOUL.md", agent + "/files/key.txt", agent + "/workspace-tree",
                agent + "/workspace-tree?sizes=false", agent + "/workspace-tree?q=key", agent + "/workspace-scan",
                agent + "/workspace-approvals", agent + "/workspace-download/key.txt", agent + "/workspace-backup",
                agent + "/skills", skill + "/files", skill + "/files/SKILL.md", skill + "/removal", skill + "/secrets",
                "/api/attachments/" + attachment)) {
            assertAnswersTheReason("GET " + route, GET(route));
        }
        for (var route : List.of(agent + "/workspace-tree/key.txt", skill + "/delete")) {
            assertAnswersTheReason("DELETE " + route, DELETE(route));
        }
        for (var verdict : List.of("approve", "reject")) {
            var route = agent + "/workspace-approvals/SOUL.md/" + verdict;
            assertAnswersTheReason("POST " + route, POST(route, "application/json", "{\"sha256\":\"0\"}"));
        }
        assertAnswersTheReason("PUT workspace", PUT(agent + "/workspace/SOUL.md", "application/json",
                "{\"content\":\"mine\"}"));
        assertAnswersTheReason("PUT skill", PUT(skill, "application/json", "{\"enabled\":false}"));
        assertAnswersTheReason("POST scrape", POST("/api/scrape-jobs", "application/json",
                "{\"agentId\":%d,\"url\":\"https://example.com/\"}".formatted(id)));
        assertAnswersTheReason("POST upload", POST("/api/chat/upload", Map.of("agentId", id.toString()),
                Map.of("files", behind.resolve("key.txt").toFile())));

        assertEquals(before, LinkedWorkspaceFixture.filesIn(behind));
        assertEquals("jf1568-key\n", Files.readString(behind.resolve("key.txt")));
    }

    /** An app's own file, which its page asks for by the app's name. */
    @Test
    void aFileAnAppsAgentMadeAnswersTheReason() {
        var slug = "jclaw-test-jf1568";
        var file = Tx.run(() -> {
            Agent agent = Agent.findById(id);
            var message = ConversationService.appendAssistantMessage(ConversationService.create(agent, "app", slug),
                    "your file", null);
            var made = new MessageAttachment();
            made.message = message;
            made.uuid = UUID.randomUUID().toString();
            made.originalFilename = "report.pdf";
            made.mimeType = "application/pdf";
            made.kind = MessageAttachment.KIND_FILE;
            made.sizeBytes = 3L;
            made.generated = true;
            made.storagePath = AGENT + "/attachments/" + message.conversation.id + "/report.pdf";
            made.save();
            return made.uuid;
        });

        assertAnswersTheReason("GET app file", GET("/api/apps/" + slug + "/files/" + file));
    }

    /** Its files stay with whoever they belong to: the other agent may have a conversation of the same number. */
    @Test
    void aConversationIsDeletedAndNoFileBehindTheLinkGoesWithIt() throws IOException {
        Long conversation = Tx.run(() -> {
            MessageAttachment picture = MessageAttachment.find("uuid = ?1", attachment).first();
            return picture.message.conversation.id;
        });
        Files.writeString(Files.createDirectories(behind.resolve("attachments/" + conversation)).resolve("theirs.png"), "x");
        var before = LinkedWorkspaceFixture.filesIn(behind);

        assertIsOk(DELETE("/api/conversations/" + conversation));

        assertNull(Tx.run(() -> Conversation.findById(conversation)));
        assertEquals(before, LinkedWorkspaceFixture.filesIn(behind));
    }

    @Test
    void thePagesOfEveryAgentStillLoadAndTheOthersSkillsShow() {
        var agents = GET("/api/agents");
        assertIsOk(agents);
        var names = new ArrayList<String>();
        JsonParser.parseString(getContent(agents)).getAsJsonArray()
                .forEach(agent -> names.add(agent.getAsJsonObject().get("name").getAsString()));
        assertTrue(names.containsAll(List.of(AGENT, OTHER)), names.toString());
        assertIsOk(GET("/api/agents/" + id));
        assertIsOk(GET("/api/agents/" + id + "/prompt-text?channelType=web"));
        assertIsOk(GET("/api/agents/" + id + "/tools"));

        var skills = GET("/api/skills/by-agent");
        assertIsOk(skills);
        assertEquals(0, json(skills).getAsJsonArray(id.toString()).size());
        assertEquals("their-skill", json(skills).getAsJsonArray(otherId.toString()).get(0).getAsJsonObject()
                .get("name").getAsString());
    }

    /** The list shows every agent's jobs, and a job is deleted with its folder left behind. */
    @Test
    void itsScrapeJobsAreListedAndDeletedAndOnlyTheirFilesAnswerTheReason() {
        var job = Tx.run(ApiLinkedWorkspaceTest::finishedJob);

        var listed = GET("/api/scrape-jobs");
        assertIsOk(listed);
        assertTrue(getContent(listed).contains("https://site.test/jf1568"), getContent(listed));
        assertAnswersTheReason("GET download", GET("/api/scrape-jobs/" + job + "/download"));

        assertIsOk(DELETE("/api/scrape-jobs/" + job));
        assertEquals(0, Tx.run(() -> ScrapeJob.count("id = ?1", job)));
    }

    /** A job runs on a thread of its own, which no turn's trust reaches, and may start before the link is there. */
    @Test
    void aScrapeJobOfTheMainAgentWritesNothingBehindALinkPutThereWhileItRuns() throws IOException {
        Tx.run(() -> ConfigService.set("shell.sandbox", "untrusted"));
        var before = LinkedWorkspaceFixture.filesIn(behind);
        var job = Tx.run(() -> ScrapeJobService.submitForTest(LinkedWorkspaceFixture.custom(Agent.MAIN_AGENT_NAME), null,
                ScrapeJobRequest.forOperator(JsonParser.parseString("""
                        {"url":"https://site.test/jf1568"}""").getAsJsonObject()), false,
                (_, listener, _) -> {
                    linkMain();
                    listener.page(new CrawlListener.Page("https://site.test/a", "https://site.test/a", 0,
                            ScrapeRung.PLAIN, ScrapeReason.OK, "# Alpha", null));
                    return new WebScrapeTool.JobCrawl("Scraped 1 page\n", null, null);
                }, (_, _, _, _) -> {}).id);

        AwaitFixture.await().untilAsserted(() -> assertEquals(1L, Tx.run(() ->
                ScrapeJob.count("id = ?1 AND completedAt IS NOT NULL", job))));
        assertEquals(before, LinkedWorkspaceFixture.filesIn(behind));
    }

    private void linkMain() {
        try {
            links.link(Agent.MAIN_AGENT_NAME, behind);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static Long finishedJob() {
        var job = new ScrapeJob();
        job.agent = Agent.findByName(AGENT);
        job.url = "https://site.test/jf1568";
        job.options = "{\"url\":\"https://site.test/jf1568\"}";
        job.state = ScrapeJob.State.SUCCEEDED;
        job.save();
        return job.id;
    }

    @Test
    void aSwitchToAServiceAgentAnswersTheReasonAndChangesNothing() {
        assertAnswersTheReason("PUT agent", PUT("/api/agents/" + id, "application/json", "{\"serviceAgent\":true}"));

        assertFalse(Tx.run(() -> Agent.<Agent>findById(id).serviceAgent));
        assertTrue(Files.exists(behind.resolve("USER.md")));
    }

    @Test
    void aNewAgentWhoseNameIsSuchALinkIsNotMade() throws IOException {
        Files.delete(links.workspaces().resolve(AGENT));
        var before = LinkedWorkspaceFixture.filesIn(behind);
        reason = LinkedWorkspaceFixture.intoAnothers(links.link("jf1568-new", behind), behind, OTHER) + ".";

        assertAnswersTheReason("POST agent", POST("/api/agents", "application/json",
                "{\"name\":\"jf1568-new\",\"modelProvider\":\"openrouter\",\"modelId\":\"gpt-4.1\"}"));

        assertNull(Tx.run(() -> Agent.findByName("jf1568-new")));
        assertEquals(before, LinkedWorkspaceFixture.filesIn(behind));
    }

    @Test
    void theOperatorRenamesAndDeletesTheAgentAsAnyOther() throws IOException {
        var before = LinkedWorkspaceFixture.filesIn(behind);

        assertIsOk(PUT("/api/agents/" + id, "application/json", "{\"name\":\"jf1568-renamed\"}"));
        assertTrue(Files.isSymbolicLink(links.workspaces().resolve("jf1568-renamed")));
        assertIsOk(DELETE("/api/agents/" + id));

        assertNull(Tx.run(() -> AgentService.findById(id)));
        assertFalse(Files.isSymbolicLink(links.workspaces().resolve("jf1568-renamed")));
        assertEquals(before, LinkedWorkspaceFixture.filesIn(behind));
    }

    @Test
    void theSamePagesOpenOnceTheLinkIsARealFolder() throws IOException {
        Files.delete(links.workspaces().resolve(AGENT));
        LinkedWorkspaceFixture.holdingAKey(links.workspaces().resolve(AGENT));

        assertIsOk(GET("/api/agents/" + id + "/files/key.txt"));
        assertIsOk(GET("/api/agents/" + id + "/workspace-tree"));
        assertIsOk(GET("/api/agents/" + id + "/skills"));
    }
}
