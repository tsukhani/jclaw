import agents.ToolContext;
import agents.ToolRegistry;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import models.Agent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.Play;
import play.test.Fixtures;
import services.AgentService;
import services.ConfigService;
import services.ConversationService;
import services.KeptSkillFiles;
import services.WorkspaceFiles;
import services.database.DatabaseService;
import tools.HarnessSandbox;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * What an agent's file tools and JClaw's own reads and writes do where the agent's workspace is a link (JF-1568). One that
 * leads to a folder the agent may not read or to another agent's workspace, or to a folder that holds either, is refused,
 * saying what to change; any other works.
 */
class LinkedWorkspaceFilesTest extends TransactionalUnitTest {

    private static final String AGENT = "jf1568-agent";
    /** Every action of the file tool, each of which would find or make its file behind a link that is followed. */
    private static final List<String> CALLS = List.of("""
            {"action":"readFile","path":"key.txt"}""", """
            {"action":"writeFile","path":"new.txt","content":"mine"}""", """
            {"action":"appendFile","path":"key.txt","content":"mine"}""", """
            {"action":"editFile","path":"key.txt","edits":[{"oldText":"jf1568","newText":"mine"}]}""", """
            {"action":"editLines","path":"key.txt","operations":[{"op":"delete","startLine":1,"endLine":1}]}""", """
            {"action":"applyPatch","patch":"*** Begin Patch\\n*** Add File: patched.txt\\n+mine\\n*** End of File\\n*** End Patch"}""", """
            {"action":"listFiles","path":"."}""");

    private LinkedWorkspaceFixture links;
    private Agent custom;

    @BeforeEach
    void setup() throws IOException {
        ShellSandboxDefaults.reset();
        Fixtures.deleteDatabase();
        links = new LinkedWorkspaceFixture();
        custom = LinkedWorkspaceFixture.custom(AGENT);
    }

    @AfterEach
    void putBack() throws IOException {
        links.close();
        ShellSandboxDefaults.reset();
    }

    private static Path holdingAKey(Path folder) throws IOException {
        return LinkedWorkspaceFixture.holdingAKey(folder);
    }

    private Path workspace(String name) {
        return links.workspaces().resolve(name);
    }

    /** A call as the turn makes it, through the registry, so the text is what the model reads. */
    private static ToolRegistry.ToolResult run(String call, Agent agent) {
        return ToolRegistry.executeRich("filesystem", call, agent, null);
    }

    private static Agent copyOf(Agent agent) {
        return AgentService.create(agent.name + "-sub-1", "openrouter", "gpt-4.1", null, null, false, agent);
    }

    private void assertRefused(Agent agent, String reason, Path behind) throws IOException {
        var before = LinkedWorkspaceFixture.filesIn(behind);
        assertEveryCallRefused(agent, reason);
        assertEquals(before, LinkedWorkspaceFixture.filesIn(behind), "a refused call leaves nothing behind");
        assertEquals("jf1568-key\n", Files.readString(behind.resolve("key.txt")));
    }

    private static void assertEveryCallRefused(Agent agent, String reason) {
        for (var call : CALLS) {
            var result = run(call, agent);

            assertEquals("Error: " + reason + ".\n\n"
                    + "What to check: JClaw opens no file for an agent while its workspace leads to a folder JClaw keeps"
                    + " from it or to another agent's workspace, to one that holds either, or out of the workspaces"
                    + " folder.\n\n"
                    + "How to retry: Do not retry. Tell the operator what to change, as above: the files open again once"
                    + " it is done.", result.text(), agent.name + ": " + call);
            assertEquals("fs_workspace_linked", JsonParser.parseString(String.valueOf(result.structuredJson()))
                    .getAsJsonObject().getAsJsonObject("error").get("code").getAsString());
        }
        assertSearchAndListingRefused(agent, reason);
    }

    /** What the agent page's Workspace panel asks. */
    private static void assertSearchAndListingRefused(Agent agent, String reason) {
        var name = agent.name;
        var searched = assertThrows(SecurityException.class, () -> WorkspaceFiles.searchWorkspace(name, "key", 10));
        assertEquals(reason, searched.getMessage());
        var listed = assertThrows(SecurityException.class, () -> WorkspaceFiles.acquireWorkspacePath(name, "key.txt"));
        assertEquals(reason, listed.getMessage());
    }

    /** Runs every call where the agent works, each on what the one before left, then puts the folder back. */
    private static void assertReadsWritesListsAndSearches(Agent agent, Path folder) throws IOException {
        var texts = CALLS.stream().map(call -> run(call, agent).text()).toList();

        assertEquals(List.of(), texts.stream().filter(text -> text.startsWith("Error")).toList(), agent.name);
        assertEquals("jf1568-key\n", texts.getFirst());
        assertEquals("mine", Files.readString(folder.resolve("new.txt")));
        assertEquals("mine", Files.readString(folder.resolve("key.txt")).strip());
        assertEquals("mine", Files.readString(folder.resolve("patched.txt")).strip());
        var listing = texts.getLast();
        assertTrue(listing.contains("key.txt") && listing.contains("new.txt") && listing.contains("patched.txt"), listing);
        assertEquals(List.of("key.txt"), namesFound(agent));
        Files.delete(folder.resolve("new.txt"));
        Files.delete(folder.resolve("patched.txt"));
        holdingAKey(folder);
    }

    private static List<String> namesFound(Agent agent) throws IOException {
        return WorkspaceFiles.searchWorkspace(agent.name, "key", 10).entries().stream()
                .map(WorkspaceFiles.WorkspaceEntry::path).toList();
    }

    @Test
    void aCustomAgentWhoseWorkspaceIsALinkIntoAHiddenFolderIsRefused() throws IOException {
        for (var hidden : List.of(WorkspaceFiles.skillStagingRoot(), WorkspaceFiles.mcpRunnerFilesRoot())) {
            var behind = holdingAKey(hidden.resolve("vault"));
            assertRefused(custom, LinkedWorkspaceFixture.into(links.link(AGENT, behind), hidden), behind);
        }
    }

    @Test
    void aCustomAgentWhoseWorkspaceIsALinkIntoAnotherAgentsIsRefused() throws IOException {
        LinkedWorkspaceFixture.custom("jf1568-other");
        for (var owner : List.of(Agent.MAIN_AGENT_NAME, "jf1568-other")) {
            var theirs = holdingAKey(workspace(owner));
            for (var behind : List.of(theirs, holdingAKey(theirs.resolve("notes/private")))) {
                assertRefused(custom, LinkedWorkspaceFixture.intoAnothers(links.link(AGENT, behind), theirs, owner),
                        behind);
            }
        }
    }

    @Test
    void aCopyOfTheAgentIsRefusedNamingTheWorkspaceItShares() throws IOException {
        var hidden = WorkspaceFiles.mcpRunnerFilesRoot();
        var behind = holdingAKey(hidden.resolve("vault"));
        var copy = copyOf(custom);
        assertRefused(copy, LinkedWorkspaceFixture.into(links.link(AGENT, behind), hidden), behind);
    }

    /** The folder of all workspaces holds hidden folders for the Main Agent, and is one itself for a custom agent. */
    @Test
    void aWorkspaceThatIsALinkToAFolderHoldingAHiddenOneIsRefused() throws IOException {
        var home = holdingAKey(workspace("home"));
        var secrets = holdingAKey(home.resolve(".ssh"));
        System.setProperty("user.home", home.toString());
        assertRefused(custom, LinkedWorkspaceFixture.holding(links.link(AGENT, home), home, secrets), home);

        var all = holdingAKey(links.workspaces());
        assertRefused(custom, LinkedWorkspaceFixture.into(links.link(AGENT, Path.of(".")), all), all);
        Files.delete(workspace(AGENT));
        assertRefused(LinkedWorkspaceFixture.main(), LinkedWorkspaceFixture.holding(
                links.link(Agent.MAIN_AGENT_NAME, Path.of(".")), all, WorkspaceFiles.skillStagingRoot()), all);
    }

    /** One that leads out of the workspaces folder is refused whoever's it is, and so is one that leads nowhere. */
    @Test
    void aWorkspaceThatIsALinkOutOfTheWorkspacesFolderOrToNothingIsRefused() throws IOException {
        var outside = holdingAKey(links.folderIn("tmp/test-linked-files"));
        var gone = workspace("gone");
        for (var agent : List.of(custom, LinkedWorkspaceFixture.main())) {
            assertRefused(agent, LinkedWorkspaceFixture.outOrNowhere(links.link(agent.name, outside)), outside);

            assertEveryCallRefused(agent, LinkedWorkspaceFixture.outOrNowhere(links.link(agent.name, gone)));
            assertFalse(Files.exists(gone), "nothing is made where the link leads");
        }
    }

    /** Its shell may write in every agent's workspace (JF-1569), so its file tools may too. */
    @Test
    void theMainAgentWithoutTheShellSandboxWorksInAnotherAgentsWorkspace() throws IOException {
        var theirs = holdingAKey(workspace(AGENT));
        links.link(Agent.MAIN_AGENT_NAME, theirs);
        assertReadsWritesListsAndSearches(LinkedWorkspaceFixture.main(), theirs);
    }

    @Test
    void theMainAgentUnderTheShellSandboxIsRefusedAnotherAgentsWorkspace() throws IOException {
        ConfigService.set(HarnessSandbox.SHELL_SANDBOX_KEY, "true");
        var theirs = holdingAKey(workspace(AGENT));
        assertRefused(LinkedWorkspaceFixture.main(), LinkedWorkspaceFixture.intoAnothers(
                links.link(Agent.MAIN_AGENT_NAME, theirs), theirs, AGENT), theirs);
    }

    /** A stop is judged as a run is: the shell of a trusted turn still works there, so what it left running can be ended. */
    @Test
    void whereOnlyUntrustedTurnsAreConfinedATrustedTurnOfTheMainAgentStopsItsCommands() throws IOException {
        ConfigService.set(HarnessSandbox.SHELL_SANDBOX_KEY, "untrusted");
        var theirs = holdingAKey(workspace(AGENT));
        var reason = LinkedWorkspaceFixture.intoAnothers(links.link(Agent.MAIN_AGENT_NAME, theirs), theirs, AGENT);

        assertTrue(stopFrom("web").contains("No background process 1 of this agent's is running."), stopFrom("web"));
        assertTrue(stopFrom("telegram").startsWith("Error: " + reason + ".\n"), stopFrom("telegram"));
    }

    private String stopFrom(String channel) {
        var conversation = ConversationService.create(custom, channel, "peer");
        return ToolContext.withConversation(conversation.id, () -> ToolRegistry.executeRich("exec", """
                {"stop":1}""", LinkedWorkspaceFixture.main(), null).text());
    }

    /** What its shell's fence hides, with {@code shell.sandbox} or without. */
    @Test
    void theMainAgentIsRefusedAHiddenFolder() throws IOException {
        for (var sandbox : List.of("false", "true")) {
            ConfigService.set(HarnessSandbox.SHELL_SANDBOX_KEY, sandbox);
            for (var hidden : List.of(WorkspaceFiles.skillStagingRoot(), WorkspaceFiles.mcpRunnerFilesRoot())) {
                var behind = holdingAKey(hidden.resolve("vault"));
                assertRefused(LinkedWorkspaceFixture.main(),
                        LinkedWorkspaceFixture.into(links.link(Agent.MAIN_AGENT_NAME, behind), hidden), behind);
            }
        }
    }

    /** Where the operator keeps the backups, or what skill updates took out of a skill, among the workspaces. */
    @Test
    void aLinkIntoABackupOrKeptFilesFolderAmongTheWorkspacesIsRefusedToEveryAgent() throws IOException {
        var backups = Files.createDirectories(workspace("operators/backups"));
        var kept = Files.createDirectories(workspace("operators/kept"));
        var savedKept = Play.configuration.getProperty(KeptSkillFiles.ROOT_PROPERTY);
        DatabaseService.backupsDirForTest = backups;
        Play.configuration.setProperty(KeptSkillFiles.ROOT_PROPERTY, kept.toString());
        try {
            for (var sandbox : List.of("false", "true")) {
                ConfigService.set(HarnessSandbox.SHELL_SANDBOX_KEY, sandbox);
                for (var hidden : List.of(backups, kept)) {
                    var behind = holdingAKey(hidden.resolve("vault"));
                    for (var agent : List.of(custom, LinkedWorkspaceFixture.main())) {
                        var link = links.link(agent.name, behind);
                        assertRefused(agent, LinkedWorkspaceFixture.into(link, hidden), behind);
                        Files.delete(link);
                    }
                }
            }
        } finally {
            DatabaseService.backupsDirForTest = null;
            Play.configuration.setProperty(KeptSkillFiles.ROOT_PROPERTY, savedKept);
        }
    }

    @Test
    void anOrdinaryFolderClosesToBothAgentsOnceASecondOnesWorkspaceLinksThere() throws IOException {
        var other = LinkedWorkspaceFixture.custom("jf1568-other");
        var shared = holdingAKey(workspace("projects/shared"));
        var first = links.link(AGENT, shared);
        assertReadsWritesListsAndSearches(custom, shared);

        var second = links.link(other.name, shared);

        assertRefused(custom, LinkedWorkspaceFixture.intoAnothers(first, shared, other.name), shared);
        assertRefused(other, LinkedWorkspaceFixture.intoAnothers(second, shared, AGENT), shared);
    }

    @Test
    void aWorkspaceThatIsALinkToAnOrdinaryFolderWorksForItsAgentAndACopy() throws IOException {
        ConfigService.set(HarnessSandbox.SHELL_SANDBOX_KEY, "true");
        var customs = holdingAKey(workspace("projects/custom"));
        var mains = holdingAKey(workspace("projects/main"));
        links.link(AGENT, customs);
        links.link(Agent.MAIN_AGENT_NAME, mains);
        for (var agent : List.of(custom, copyOf(custom))) assertReadsWritesListsAndSearches(agent, customs);
        assertReadsWritesListsAndSearches(LinkedWorkspaceFixture.main(), mains);
    }

    /** Every other tool that opens a file at a path the model gives, and the stop of a command an earlier run left there. */
    @Test
    void everyOtherToolThatReachesTheWorkspaceIsRefused() throws IOException {
        LinkedWorkspaceFixture.custom("jf1568-other");
        var behind = holdingAKey(workspace("jf1568-other"));
        var reason = LinkedWorkspaceFixture.intoAnothers(links.link(AGENT, behind), behind, "jf1568-other");
        var before = LinkedWorkspaceFixture.filesIn(behind);

        for (var call : Map.of(
                "documents", """
                        {"action":"writeDocument","path":"new.html","content":"mine"}""",
                "app_install", """
                        {"action":"validate","slug":"notes"}""",
                "printer", """
                        {"action":"print","host":"127.0.0.1","path":"key.txt"}""",
                "exec", """
                        {"stop":1}""").entrySet()) {
            var text = ToolRegistry.executeRich(call.getKey(), call.getValue(), custom, null).text();

            assertTrue(text.startsWith("Error: " + reason + ".\n"), call.getKey() + ": " + text);
        }
        assertEquals(before, LinkedWorkspaceFixture.filesIn(behind));
    }

    @Test
    void aCopyWorksInTheWorkspaceItShares() throws IOException {
        assertReadsWritesListsAndSearches(copyOf(custom), holdingAKey(workspace(AGENT)));
    }

    @Test
    void aWorkspaceBelowAHiddenFolderWorksAsWrittenAndAsALinkToAFolderBesideIt() throws IOException {
        ConfigService.set(HarnessSandbox.SHELL_SANDBOX_KEY, "true");
        links.keepWorkspacesIn(links.folderIn("logs").resolve("workspace"));
        for (var agent : List.of(custom, LinkedWorkspaceFixture.main())) {
            assertReadsWritesListsAndSearches(agent, holdingAKey(workspace(agent.name)));

            var ordinary = holdingAKey(workspace(agent.name + "-files"));
            links.link(agent.name, ordinary);
            assertReadsWritesListsAndSearches(agent, ordinary);
        }
    }

    @Test
    void aWorkspaceInAHomeFolderReachedThroughALinkWorks() throws IOException {
        ConfigService.set(HarnessSandbox.SHELL_SANDBOX_KEY, "true");
        var home = Files.createDirectories(links.folderIn("logs").resolve("home"));
        var address = Files.createSymbolicLink(links.folderIn("tmp/test-linked-files").resolve("home"), home);
        System.setProperty("user.home", address.toString());
        links.keepWorkspacesIn(address.resolve("jclaw/workspace"));
        for (var agent : List.of(custom, LinkedWorkspaceFixture.main())) {
            assertReadsWritesListsAndSearches(agent, holdingAKey(workspace(agent.name)));
        }
    }

    @Test
    void theFilesOpenAgainOnceTheLinkIsARealFolder() throws IOException {
        var behind = holdingAKey(WorkspaceFiles.mcpRunnerFilesRoot().resolve("vault"));
        var link = links.link(AGENT, behind);
        assertRefused(custom, LinkedWorkspaceFixture.into(link, behind.getParent()), behind);

        Files.delete(link);
        assertReadsWritesListsAndSearches(custom, holdingAKey(link));
    }

    /** The Main Agent's global paths, which its {@code allowGlobalPaths} toggle opens, are refused with the rest. */
    @Test
    void aGlobalPathIsRefusedTooWhereTheMainAgentsWorkspaceIs() throws IOException {
        ConfigService.set("agent.main.shell.allowGlobalPaths", "true");
        var hidden = WorkspaceFiles.mcpRunnerFilesRoot();
        var behind = holdingAKey(hidden.resolve("vault"));
        var link = links.link(Agent.MAIN_AGENT_NAME, behind);
        var args = new JsonObject();
        args.addProperty("action", "readFile");
        args.addProperty("path", holdingAKey(links.folderIn("tmp/test-linked-files")).resolve("key.txt").toString());

        var result = run(args.toString(), LinkedWorkspaceFixture.main());

        assertTrue(result.text().startsWith("Error: " + LinkedWorkspaceFixture.into(link, hidden) + "."), result.text());
    }
}
