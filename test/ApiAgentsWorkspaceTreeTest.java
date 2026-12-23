import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import models.Agent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.mvc.Http;
import play.test.FunctionalTest;
import services.AgentService;
import services.Tx;
import services.WorkspaceFiles;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.attribute.FileTime;
import java.util.function.Supplier;

/**
 * JCLAW-1247: {@code GET /api/agents/{id}/workspace-tree}. Every agent here carries a
 * unique name so its workspace directory under {@code workspace-test} is this class's own,
 * whatever earlier classes in the JVM left there.
 */
class ApiAgentsWorkspaceTreeTest extends FunctionalTest {

    @BeforeEach
    void setup() {
        AuthFixture.seedAdminPassword("changeme");
    }

    @AfterEach
    void dropCookieJar() {
        clearCookies();
    }

    private void login() {
        clearCookies();
        var response = POST("/api/auth/login", "application/json",
                "{\"username\": \"admin\", \"password\": \"changeme\"}");
        assertIsOk(response);
    }

    /** A request carrying the internal bearer token — indistinguishable from a jclaw_api call. */
    private static Http.Request agentRequest() {
        var request = newRequest();
        var token = AuthFixture.seedBearerToken();
        request.headers.put("authorization", new Http.Header("authorization", "Bearer " + token));
        return request;
    }

    /** The bearer response stamps the shared cookie jar with the agent principal; wipe it. */
    private Http.Response asAgent(Supplier<Http.Response> call) {
        try {
            return call.get();
        }
        finally {
            clearCookies();
        }
    }

    private static String uniqueName(String stem) {
        return "jclaw1247-" + stem + "-" + System.nanoTime();
    }

    private static Agent createAgent(String name) {
        return Tx.run(() -> AgentService.create(name, "openrouter", "gpt-4.1"));
    }

    private static JsonObject entryNamed(JsonArray entries, String name) {
        for (var el : entries) {
            var obj = el.getAsJsonObject();
            if (name.equals(obj.get("name").getAsString())) return obj;
        }
        throw new AssertionError("no entry named " + name + " in " + entries);
    }

    @Test
    void listsTheTreeWithProtectedMarkersAggregateSizesAndATotal() {
        login();
        var agent = createAgent(uniqueName("tree"));
        WorkspaceFiles.writeWorkspaceFile(agent.name, "notes/todo.txt", "todo");
        WorkspaceFiles.writeWorkspaceFile(agent.name, ".hidden", "xy");

        var response = GET("/api/agents/" + agent.id + "/workspace-tree?open=notes");

        assertIsOk(response);
        assertContentType("application/json", response);
        var body = JsonParser.parseString(getContent(response)).getAsJsonObject();
        var entries = body.getAsJsonArray("entries");
        assertTrue(body.get("total").getAsLong() > 6,
                "total covers the scaffolded persona files as well as the two written here");
        var agentMd = entryNamed(entries, "AGENT.md");
        assertTrue(agentMd.get("protected").getAsBoolean(), "a Standing Orders file is marked protected");
        assertEquals("file", agentMd.get("kind").getAsString());
        assertTrue(agentMd.get("children").isJsonNull(), "a file entry carries no children");
        var notes = entryNamed(entries, "notes");
        assertEquals("dir", notes.get("kind").getAsString());
        assertEquals(4, notes.get("size").getAsLong(), "a folder's size aggregates its contents");
        assertFalse(notes.get("protected").getAsBoolean());
        var todo = entryNamed(notes.getAsJsonArray("children"), "todo.txt");
        assertEquals("notes/todo.txt", todo.get("path").getAsString());
        assertEquals(2, entryNamed(entries, ".hidden").get("size").getAsLong(), "dotfiles are listed");
    }

    @Test
    void eachEntryCarriesWhenItLastChangedAndAFolderTheNewestChangeUnderIt() throws IOException {
        login();
        var agent = createAgent(uniqueName("modified"));
        WorkspaceFiles.writeWorkspaceFile(agent.name, "notes/todo.txt", "todo");
        var root = WorkspaceFiles.workspacePath(agent.name);
        Files.setLastModifiedTime(root.resolve("notes/todo.txt"), FileTime.fromMillis(1_700_000_003_000L));
        Files.setLastModifiedTime(root.resolve("notes"), FileTime.fromMillis(1_700_000_000_000L));

        var response = GET("/api/agents/" + agent.id + "/workspace-tree?open=notes");

        assertIsOk(response);
        var entries = JsonParser.parseString(getContent(response)).getAsJsonObject().getAsJsonArray("entries");
        var notes = entryNamed(entries, "notes");
        assertEquals(1_700_000_003_000L, notes.get("modified").getAsLong());
        assertEquals(1_700_000_003_000L,
                entryNamed(notes.getAsJsonArray("children"), "todo.txt").get("modified").getAsLong());
    }

    @Test
    void aSubAgentListsItsRootAgentsWorkspace() {
        login();
        var parent = createAgent(uniqueName("parent"));
        WorkspaceFiles.writeWorkspaceFile(parent.name, "shared.txt", "shared");
        var child = Tx.run(() -> AgentService.create(uniqueName("child"), "openrouter",
                "gpt-4.1", null, null, false, parent));

        var response = GET("/api/agents/" + child.id + "/workspace-tree");

        assertIsOk(response);
        var entries = JsonParser.parseString(getContent(response)).getAsJsonObject().getAsJsonArray("entries");
        assertEquals(6, entryNamed(entries, "shared.txt").get("size").getAsLong(),
                "the sub-agent sees the shared workspace its parent owns");
    }

    @Test
    void agentPrincipalIsRefusedWithOperatorOnly() {
        var victim = createAgent(uniqueName("victim"));

        var response = asAgent(() -> GET(agentRequest(), "/api/agents/" + victim.id + "/workspace-tree"));

        assertStatus(403, response);
        assertTrue(getContent(response).contains("operator_only"),
                "expected the operator_only error code; got: " + getContent(response));
    }

    @Test
    void unknownAgentIs404() {
        login();
        var response = GET("/api/agents/999999999/workspace-tree");
        assertStatus(404, response);
    }

    @Test
    void aFolderThatIsNotOpenedComesWithoutItsEntries() {
        login();
        var agent = createAgent(uniqueName("closed"));
        WorkspaceFiles.writeWorkspaceFile(agent.name, "notes/todo.txt", "todo");

        var response = GET("/api/agents/" + agent.id + "/workspace-tree");

        assertIsOk(response);
        var notes = entryNamed(JsonParser.parseString(getContent(response)).getAsJsonObject().getAsJsonArray("entries"), "notes");
        assertEquals(4, notes.get("size").getAsLong());
        assertTrue(notes.get("children").isJsonNull(), "the page loads a folder's entries when it is opened");
    }

    @Test
    void sizesFalseListsTheRowsAndLeavesWhatNeedsAWalkUncounted() {
        login();
        var agent = createAgent(uniqueName("rows"));
        WorkspaceFiles.writeWorkspaceFile(agent.name, "notes/todo.txt", "todo");
        WorkspaceFiles.writeWorkspaceFile(agent.name, "notes/deep/plan.txt", "plan!");

        var response = GET("/api/agents/" + agent.id + "/workspace-tree?open=notes&sizes=false");

        assertIsOk(response);
        var body = JsonParser.parseString(getContent(response)).getAsJsonObject();
        assertTrue(body.get("total").isJsonNull(), "the total needs the whole workspace walked");
        var notes = entryNamed(body.getAsJsonArray("entries"), "notes");
        assertTrue(notes.get("size").isJsonNull(), "a folder's size needs its subtree walked");
        assertTrue(notes.get("modified").isJsonNull(), "so does its newest change");
        var children = notes.getAsJsonArray("children");
        assertEquals(4, entryNamed(children, "todo.txt").get("size").getAsLong(), "a file carries its own size");
        assertTrue(entryNamed(children, "deep").get("children").isJsonNull(),
                "a folder that is not open comes without its entries");
    }

    @Test
    void sizesTrueCountsAsTheDefaultDoes() {
        login();
        var agent = createAgent(uniqueName("sized"));
        WorkspaceFiles.writeWorkspaceFile(agent.name, "notes/todo.txt", "todo");

        var response = GET("/api/agents/" + agent.id + "/workspace-tree?sizes=true");

        assertIsOk(response);
        var notes = entryNamed(JsonParser.parseString(getContent(response)).getAsJsonObject().getAsJsonArray("entries"), "notes");
        assertEquals(4, notes.get("size").getAsLong());
    }

    @Test
    void aPathListsThatFolderAndEachOpenFolderUnderIt() {
        login();
        var agent = createAgent(uniqueName("path"));
        WorkspaceFiles.writeWorkspaceFile(agent.name, "notes/todo.txt", "todo");
        WorkspaceFiles.writeWorkspaceFile(agent.name, "notes/deep/plan.txt", "plan!");

        var response = GET("/api/agents/" + agent.id + "/workspace-tree?path=notes&open=notes%2Fdeep&open=notes%2Fdeep");

        assertIsOk(response);
        var body = JsonParser.parseString(getContent(response)).getAsJsonObject();
        assertEquals(9, body.get("total").getAsLong(), "the total is the listed folder's");
        var entries = body.getAsJsonArray("entries");
        assertEquals(2, entries.size());
        var deep = entryNamed(entries, "deep");
        assertEquals("notes/deep", deep.get("path").getAsString());
        assertEquals("notes/deep/plan.txt",
                entryNamed(deep.getAsJsonArray("children"), "plan.txt").get("path").getAsString(),
                "a repeated open folder is listed once");
        assertEquals("notes/todo.txt", entryNamed(entries, "todo.txt").get("path").getAsString());
    }

    @Test
    void aPathThatNamesNoFolderIs404() {
        login();
        var agent = createAgent(uniqueName("nofolder"));
        WorkspaceFiles.writeWorkspaceFile(agent.name, "notes/todo.txt", "todo");

        assertStatus(404, GET("/api/agents/" + agent.id + "/workspace-tree?path=missing"));
        assertStatus(404, GET("/api/agents/" + agent.id + "/workspace-tree?path=notes%2Ftodo.txt"));
    }

    @Test
    void aPathOutsideTheWorkspaceIs403() {
        login();
        var agent = createAgent(uniqueName("escape"));

        var response = GET("/api/agents/" + agent.id + "/workspace-tree?path=..%2F..");

        assertStatus(403, response);
    }

    @Test
    void aQuerySearchesTheWholeWorkspaceByName() {
        login();
        var agent = createAgent(uniqueName("search"));
        WorkspaceFiles.writeWorkspaceFile(agent.name, "notes/todo.txt", "todo");
        WorkspaceFiles.writeWorkspaceFile(agent.name, "notes/other.txt", "other");

        var response = GET("/api/agents/" + agent.id + "/workspace-tree?q=TODO&path=ignored");

        assertIsOk(response);
        var body = JsonParser.parseString(getContent(response)).getAsJsonObject();
        assertEquals(1, body.get("matches").getAsInt());
        assertEquals(1, body.get("shown").getAsInt());
        var notes = entryNamed(body.getAsJsonArray("entries"), "notes");
        assertEquals(9, notes.get("size").getAsLong(), "a folder leading to a match keeps its whole size");
        var children = notes.getAsJsonArray("children");
        assertEquals(1, children.size());
        assertEquals("notes/todo.txt", children.get(0).getAsJsonObject().get("path").getAsString());
    }

    @Test
    void aBlankQueryListsTheRoot() {
        login();
        var agent = createAgent(uniqueName("blank"));
        WorkspaceFiles.writeWorkspaceFile(agent.name, "notes/todo.txt", "todo");

        var response = GET("/api/agents/" + agent.id + "/workspace-tree?q=%20");

        assertIsOk(response);
        var body = JsonParser.parseString(getContent(response)).getAsJsonObject();
        assertFalse(body.has("matches"), "a blank query is no search: " + body);
        assertEquals(4, entryNamed(body.getAsJsonArray("entries"), "notes").get("size").getAsLong());
    }
}
