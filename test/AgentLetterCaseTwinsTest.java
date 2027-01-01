import com.google.gson.JsonParser;
import models.Agent;
import models.Conversation;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import play.mvc.Http.Response;
import play.test.Fixtures;
import play.test.FunctionalTest;
import services.AgentService;
import services.ConversationService;
import services.EventLogger;
import services.Tx;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.SortedMap;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * JF-44: two agents whose names differ in letter case alone, which an install can hold from before the API refused the
 * second, and an agent renamed in letter case alone. Where the disk ignores letter case, as macOS's does, two such names
 * open one folder, and elsewhere two: every test here asserts what holds on either.
 */
class AgentLetterCaseTwinsTest extends FunctionalTest {

    private static final String OLDER = "Jf44-Twin";
    private static final String NEWER = "jf44-twin";
    private static final String RENAMED = "jf44-renamed";

    private LinkedWorkspaceFixture fixture;
    private Path workspaces;

    @BeforeEach
    void setUp() throws IOException {
        Fixtures.deleteDatabase();
        AuthFixture.seedAdminPassword("changeme");
        assertIsOk(POST("/api/auth/login", "application/json", """
                {"username": "admin", "password": "changeme"}
                """));
        fixture = new LinkedWorkspaceFixture();
        workspaces = fixture.workspaces();
    }

    @AfterEach
    void tearDown() throws IOException {
        Fixtures.deleteDatabase();
        fixture.close();
    }

    // --- a stored pair ---

    @Test
    void bothOfAPairLoadAndSave() {
        for (var agent : List.of(agent(OLDER), agent(NEWER))) {
            var url = "/api/agents/" + agent.id;
            assertIsOk(PUT(url, "application/json", "{\"name\": \"" + agent.name + "\", \"description\": \"saved\"}"));
            assertIsOk(PUT(url + "/workspace/AGENT.md", "application/json", "{\"content\": \"for " + agent.name + "\"}"));

            assertEquals("saved", Tx.run(() -> Agent.<Agent>findById(agent.id).description));
            assertEquals("{\"filename\":\"AGENT.md\",\"content\":\"for " + agent.name + "\"}",
                    getContent(GET(url + "/workspace/AGENT.md")));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void deletingOneOfAPairLeavesTheOthersFiles(boolean older) throws IOException {
        var pair = pair(older);
        var theirs = filesUnder(workspaces.resolve(pair.kept.name));

        assertIsOk(DELETE("/api/agents/" + pair.changed.id));

        assertNull(Tx.run(() -> AgentService.findById(pair.changed.id)));
        assertEquals("kept", theirs.get("theirs.txt"));
        assertEquals(theirs, filesUnder(workspaces.resolve(pair.kept.name)));
        assertEquals(1, foldersIn(workspaces).size(), "the deleted agent's own folder is gone");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void renamingOneOfAPairLeavesTheOthersFilesAndTakesItsOwn(boolean older) throws IOException {
        var pair = pair(older);
        var theirs = filesUnder(workspaces.resolve(pair.kept.name));
        var own = filesUnder(workspaces.resolve(pair.changed.name));

        assertIsOk(rename(pair.changed, RENAMED));

        assertEquals(RENAMED, Tx.run(() -> Agent.<Agent>findById(pair.changed.id).name));
        assertEquals(List.of("kept", "own"), List.of(theirs.get("theirs.txt"), own.get("own.txt")));
        assertEquals(theirs, filesUnder(workspaces.resolve(pair.kept.name)));
        assertEquals(own, filesUnder(workspaces.resolve(RENAMED)));
        assertEquals(2, foldersIn(workspaces).size());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void neitherOfAPairCanTakeTheOthersName(boolean older) throws IOException {
        var pair = pair(older);
        var before = filesUnder(workspaces);

        var refused = rename(pair.changed, pair.kept.name);

        assertStatus(409, refused);
        assertEquals("An agent named '" + pair.kept.name + "' already exists",
                JsonParser.parseString(getContent(refused)).getAsJsonObject().get("message").getAsString());
        assertEquals(pair.changed.name, Tx.run(() -> Agent.<Agent>findById(pair.changed.id).name));
        assertEquals(before, filesUnder(workspaces));
    }

    @Test
    void aRenameOfOneOfAPairThatRollsBackLeavesTheFoldersAsTheyWere() throws IOException {
        var pair = pair(false);
        var before = filesUnder(workspaces);

        assertRollsBack(() -> renamed(pair.changed, RENAMED));

        assertEquals(NEWER, Tx.run(() -> Agent.<Agent>findById(pair.changed.id).name));
        assertEquals(before, filesUnder(workspaces));
    }

    /** Only a copy can stop halfway: a folder of the agent's own is moved in one step. */
    @Test
    void aRenameThatCannotCopyAFileLeavesTheFoldersAsTheyWere() throws IOException {
        assumeTrue(ignoresLetterCase(), "this file system tells letter cases apart");
        var pair = pair(false);
        var before = filesUnder(workspaces);
        var locked = workspaces.resolve(NEWER).resolve("own.txt").toFile();
        assertTrue(locked.setReadable(false));
        assumeFalse(locked.canRead(), "this user reads every file");

        var refused = assertThrows(UncheckedIOException.class, () -> rename(pair.changed, RENAMED));

        assertTrue(locked.setReadable(true));
        assertEquals("Failed to move agent workspace on rename: " + workspaces.resolve(OLDER).resolve("own.txt"),
                refused.getMessage());
        assertEquals(NEWER, Tx.run(() -> Agent.<Agent>findById(pair.changed.id).name));
        assertEquals(before, filesUnder(workspaces));
    }

    @Test
    void theLogSaysWhyADeletedAgentsFolderStays() throws IOException {
        var pair = pair(false);

        var logged = EventLogger.captureForTest(() -> Tx.run(() -> AgentService.delete(Agent.findById(pair.changed.id))));

        var kept = "INFO Kept the workspace of deleted agent jf44-twin: the agent Jf44-Twin works in it too";
        assertEquals(ignoresLetterCase() ? List.of(kept, "INFO Agent deleted") : List.of("INFO Agent deleted"),
                logged.stream().filter(event -> "agent".equals(event.category()))
                        .map(event -> event.level() + " " + event.message()).toList());
    }

    /** The other's folder is no reason to keep one nobody works in. */
    @Test
    void deletingBothOfAPairInTurnLeavesNothing() throws IOException {
        var pair = pair(false);

        assertIsOk(DELETE("/api/agents/" + pair.changed.id));
        assertIsOk(DELETE("/api/agents/" + pair.kept.id));

        assertEquals(List.of(), foldersIn(workspaces));
    }

    @Test
    void aDeletedAgentsAttachmentsGoAndTheOthersStay() throws IOException {
        var pair = pair(false);
        var gone = attachment(pair.changed);
        var kept = attachment(pair.kept);

        assertIsOk(DELETE("/api/agents/" + pair.changed.id));

        assertFalse(Files.exists(gone));
        assertEquals("a photo", Files.readString(kept));
    }

    /** One link stands at both names, and it leads to a folder neither delete touches. */
    @Test
    void aLinkThatIsAPairsWorkspaceStaysForTheOther() throws IOException {
        var pair = pair(false);
        var shared = LinkedWorkspaceFixture.holdingAKey(workspaces.resolve("shared"));
        fixture.link(pair.changed.name, shared);
        if (!ignoresLetterCase()) fixture.link(pair.kept.name, shared);

        assertIsOk(rename(pair.changed, RENAMED));
        assertEquals(shared, Files.readSymbolicLink(workspaces.resolve(pair.kept.name)));
        assertEquals(shared, Files.readSymbolicLink(workspaces.resolve(RENAMED)));

        assertIsOk(rename(pair.changed, "jf44-elsewhere"));
        assertIsOk(DELETE("/api/agents/" + pair.changed.id));
        assertEquals(shared, Files.readSymbolicLink(workspaces.resolve(pair.kept.name)));
        assertEquals("jf1568-key\n", Files.readString(shared.resolve("key.txt")));
    }

    /** What a command left in the folder besides plain files: a link stays a link, and a FIFO holds up nothing. */
    @Test
    void renamingOneOfAPairTakesItsLinksAndExecutablesAndPassesAFifoBy() throws Exception {
        var pair = pair(false);
        var own = workspaces.resolve(pair.changed.name);
        Files.createDirectories(own.resolve("bin"));
        Files.createSymbolicLink(own.resolve("bin/tool"), Path.of("../run.sh"));
        assertTrue(Files.writeString(own.resolve("run.sh"), "echo hi").toFile().setExecutable(true));
        var fifo = FifoFixture.make(own.resolve("pipe"));

        assertIsOk(FifoFixture.withoutWaitingOn(fifo, () -> rename(pair.changed, RENAMED)));

        var moved = workspaces.resolve(RENAMED);
        assertEquals(Path.of("../run.sh"), Files.readSymbolicLink(moved.resolve("bin/tool")));
        assertTrue(Files.isExecutable(moved.resolve("run.sh")));
        assertEquals(!ignoresLetterCase(), Files.exists(moved.resolve("pipe")), "a folder of its own is moved whole");
    }

    /** A subagent works in its root's folder, so one named like a root agent but for letter case never had that one's. */
    @Test
    void deletingASubagentNamedLikeAnotherAgentLeavesThatOnesFiles() throws IOException {
        var other = agent(OLDER);
        Files.writeString(workspaces.resolve(OLDER).resolve("theirs.txt"), "kept");
        var before = filesUnder(workspaces);
        var subagent = Tx.run(() -> AgentService.create(NEWER, "openrouter", "gpt-4.1", null, null, false,
                Agent.findById(AgentService.create("jf44-root", "openrouter", "gpt-4.1").id)));
        LinkedWorkspaceFixture.deleteTree(workspaces.resolve("jf44-root"));

        assertIsOk(DELETE("/api/agents/" + subagent.id));

        assertEquals(before, filesUnder(workspaces));
        assertNotNull(Tx.run(() -> AgentService.findById(other.id)));
    }

    // --- a rename in letter case alone ---

    @Test
    void aRenameInLetterCaseAloneKeepsTheFilesUnderTheNewSpelling() throws IOException {
        var agent = agent(OLDER);
        Files.writeString(workspaces.resolve(OLDER).resolve("own.txt"), "own");
        var files = filesUnder(workspaces.resolve(OLDER));

        assertIsOk(rename(agent, NEWER));

        assertEquals(NEWER, Tx.run(() -> Agent.<Agent>findById(agent.id).name));
        assertEquals(files, filesUnder(workspaces.resolve(NEWER)));
        assertEquals(List.of(NEWER), foldersIn(workspaces));
        assertIsOk(DELETE("/api/agents/" + agent.id));
        assertEquals(List.of(), foldersIn(workspaces));
    }

    @Test
    void aLinkedWorkspaceTakesTheNewSpellingAndLeadsWhereItDid() throws IOException {
        var agent = agent(OLDER);
        var shared = LinkedWorkspaceFixture.holdingAKey(workspaces.resolve("shared"));
        fixture.link(OLDER, shared);

        assertIsOk(rename(agent, NEWER));

        assertEquals(List.of(NEWER, "shared"), foldersIn(workspaces));
        assertEquals(shared, Files.readSymbolicLink(workspaces.resolve(NEWER)));
    }

    @Test
    void aRenameInLetterCaseAloneThatRollsBackPutsTheSpellingBack() throws IOException {
        var agent = agent(OLDER);
        var before = filesUnder(workspaces);

        assertRollsBack(() -> renamed(agent, NEWER));

        assertEquals(OLDER, Tx.run(() -> Agent.<Agent>findById(agent.id).name));
        assertEquals(before, filesUnder(workspaces));
    }

    // --- helpers ---

    private record Pair(Agent changed, Agent kept) {}

    /** The pair with a file each, in one folder or in two; {@code older} says which of them the test changes. */
    private Pair pair(boolean older) throws IOException {
        var first = agent(OLDER);
        var second = agent(NEWER);
        var pair = older ? new Pair(first, second) : new Pair(second, first);
        Files.writeString(workspaces.resolve(pair.changed.name).resolve("own.txt"), "own");
        Files.writeString(workspaces.resolve(pair.kept.name).resolve("theirs.txt"), "kept");
        return pair;
    }

    private static Agent agent(String name) {
        return Tx.run(() -> AgentService.create(name, "openrouter", "gpt-4.1"));
    }

    private boolean ignoresLetterCase() {
        return Files.exists(workspaces.resolveSibling("WORKSPACE"));
    }

    private static Response rename(Agent agent, String name) {
        return PUT("/api/agents/" + agent.id, "application/json", "{\"name\": \"" + name + "\"}");
    }

    private static void renamed(Agent agent, String name) {
        AgentService.update(Agent.findById(agent.id), name, agent.modelProvider, agent.modelId, true);
    }

    private static void assertRollsBack(Runnable work) {
        var thrown = assertThrows(IllegalStateException.class, () -> Tx.run(() -> {
            work.run();
            throw new IllegalStateException("rolled back");
        }));
        assertEquals("rolled back", thrown.getMessage());
    }

    private static Path attachment(Agent agent) throws IOException {
        var conversation = Tx.run(() -> ConversationService.create(Agent.findById(agent.id), "web", "jf44").id);
        assertEquals(1L, (long) Tx.run(() -> Conversation.count("id = ?1", conversation)));
        var folder = Files.createDirectories(AgentService.workspacePath(agent.name).resolve("attachments/" + conversation));
        return Files.writeString(folder.resolve("photo.txt"), "a photo");
    }

    private static List<String> foldersIn(Path folder) throws IOException {
        try (var files = Files.list(folder)) {
            return files.map(file -> file.getFileName().toString()).sorted().toList();
        }
    }

    /** Everything under {@code folder} by its path there, no link followed: a file's text, and where a link leads. */
    private static SortedMap<String, String> filesUnder(Path folder) throws IOException {
        var found = new TreeMap<String, String>();
        for (var file : LinkedWorkspaceFixture.filesIn(folder)) {
            var what = Files.isSymbolicLink(file) ? "-> " + Files.readSymbolicLink(file)
                    : Files.isDirectory(file) ? "a folder" : Files.readString(file, StandardCharsets.ISO_8859_1);
            found.put(folder.relativize(file).toString(), what);
        }
        return found;
    }
}
