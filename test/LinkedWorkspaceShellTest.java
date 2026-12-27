import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import models.Agent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import play.Play;
import play.test.Fixtures;
import services.AgentService;
import services.ConfigService;
import services.WorkspaceFiles;
import tools.HarnessSandbox;
import tools.ShellExecTool;
import utils.TestJvm;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * {@code exec} for an agent whose workspace is a link. One that leads to a folder hidden from the agent's shell (JF-1544)
 * or to another agent's workspace (JF-1569), or to a folder that holds either, is refused, saying what to change; any
 * other works, as a workspace below a hidden folder does.
 */
class LinkedWorkspaceShellTest extends TransactionalUnitTest {

    private static final String WORKSPACE_PATH_KEY = "jclaw.workspace.path";
    private static final String AGENT = "jf1544-agent";
    private static final String SKILLS_PATH_KEY = "jclaw.skills.path";
    private static final String READ_AND_WRITE = "cat key.txt; { echo mine > new.txt; } 2>/dev/null && echo wrote";

    private final ShellExecTool tool = new ShellExecTool();
    private final List<Path> made = new ArrayList<>();
    private String savedRoot;
    private String savedSkills;
    private String savedHome;
    /** A workspace root of the test's own, so {@code main}'s workspace can be a link here. */
    private Path workspaces;
    private Agent custom;

    @BeforeEach
    void setup() throws IOException {
        ShellSandboxDefaults.reset();
        Fixtures.deleteDatabase();
        savedRoot = Play.configuration.getProperty(WORKSPACE_PATH_KEY);
        savedSkills = Play.configuration.getProperty(SKILLS_PATH_KEY);
        savedHome = System.getProperty("user.home");
        // Not in the temp folder: a Linux run has one of its own, which would hide these files whatever the sandbox does.
        workspaces = keepWorkspacesIn(folderIn("tmp/test-linked-workspace").resolve("workspace"));
        custom = AgentService.create(AGENT, "openrouter", "gpt-4.1");
        ConfigService.set("shell.allowlist", "echo,cat");
    }

    @AfterEach
    void putBack() throws IOException {
        Play.configuration.setProperty(WORKSPACE_PATH_KEY, savedRoot);
        Play.configuration.setProperty(SKILLS_PATH_KEY, savedSkills);
        System.setProperty("user.home", savedHome);
        ShellSandboxDefaults.reset();
        for (var folder : made) deleteTree(folder);
    }

    private Path folderIn(String parent) throws IOException {
        var folder = Files.createDirectories(Play.applicationPath.toPath().resolve(parent)
                .resolve(TestJvm.number() + "-" + UUID.randomUUID())).toRealPath();
        made.add(folder);
        return folder;
    }

    private static Path keepWorkspacesIn(Path root) throws IOException {
        Files.createDirectories(root);
        Play.configuration.setProperty(WORKSPACE_PATH_KEY, root.toString());
        return root.toRealPath();
    }

    private static void deleteTree(Path folder) throws IOException {
        if (!Files.exists(folder, LinkOption.NOFOLLOW_LINKS)) return;
        try (var files = Files.walk(folder)) {
            for (var p : files.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
        }
    }

    /** {@code folder} with a key to read in it, made if it is missing. */
    private static Path holdingAKey(Path folder) throws IOException {
        Files.writeString(Files.createDirectories(folder).resolve("key.txt"), "jf1544-key\n");
        return folder;
    }

    /** Puts a link to {@code target} in place of {@code agent}'s workspace. */
    private Path linkWorkspace(Agent agent, Path target) throws IOException {
        var workspace = workspaces.resolve(agent.name);
        deleteTree(workspace);
        return Files.createSymbolicLink(workspace, target);
    }

    /** {@code main}, unsaved: it is provisioned by code, and its id matches no row. */
    private static Agent main() {
        var main = new Agent();
        main.id = Long.MAX_VALUE;
        main.name = Agent.MAIN_AGENT_NAME;
        return main;
    }

    private static String arguments(String command) {
        var args = new JsonObject();
        args.addProperty("command", command);
        return args.toString();
    }

    private static void assumeWorkingSandbox() {
        var ready = HarnessSandbox.availability();
        assumeTrue(ready.available(), "no working sandbox here: " + ready.reason());
    }

    /** The temp folder a custom agent's run on macOS gets for {@code writeRoot} goes with the test's own folders. */
    private void removeTempFolderOf(Path writeRoot) {
        made.add(HarnessSandbox.customAgentTempDir(writeRoot.toFile()));
    }

    private void assertReadsAndWrites(Agent agent, Path folder) throws IOException {
        removeTempFolderOf(folder);
        var result = tool.execute(arguments(READ_AND_WRITE), agent);

        assertEquals("jf1544-key\nwrote", outcome(result), agent.name + ": " + result);
        assertEquals("mine\n", Files.readString(folder.resolve("new.txt")));
        Files.delete(folder.resolve("new.txt"));
    }

    /** What {@code command} printed, or that it did not run. */
    private static String outcome(String result) {
        return result.startsWith("{") ? JsonParser.parseString(result).getAsJsonObject().get("output").getAsString()
                : "did not run";
    }

    private static List<Path> filesIn(Path folder) throws IOException {
        try (var files = Files.walk(folder)) {
            return files.sorted().toList();
        }
    }

    private void assertRefused(Agent agent, Path link, Path hidden, Path behind) throws IOException {
        assertRefused(agent, arguments(READ_AND_WRITE), link, hidden, behind);
    }

    private void assertRefused(Agent agent, String arguments, Path link, Path hidden, Path behind) throws IOException {
        assertRefusedSaying(link + ", the agent's workspace, leads through a link into " + hidden
                + ", which its shell may not read. Replace the link with a real folder", agent, arguments, behind);
    }

    private void assertRefusedHolding(Agent agent, Path link, Path hidden, Path behind) throws IOException {
        assertRefusedSaying(link + ", the agent's workspace, leads through a link to " + behind + ", and its shell may not"
                + " read " + hidden + " in it. Replace the link with a real folder", agent, arguments(READ_AND_WRITE),
                behind);
    }

    /** {@code agent}'s workspace, a link to {@code behind}, leads into {@code folder}, where {@code owner} works. */
    private void assertRefusedInto(Agent agent, Path link, String owner, Path folder, Path behind) throws IOException {
        assertRefusedSaying(link + ", the agent's workspace, leads through a link into " + folder + ", the workspace of the"
                + " agent " + owner + ". Replace the link with a real folder", agent, arguments(READ_AND_WRITE), behind);
    }

    private void assertRefusedSaying(String reason, Agent agent, String arguments, Path behind) throws IOException {
        var before = filesIn(behind);
        var result = tool.execute(arguments, agent);

        assertEquals("did not run", outcome(result), agent.name);
        assertEquals("Error: `" + READ_AND_WRITE + "` did not run: " + reason + ".\n\n"
                + "What to check: JClaw refuses every command of this agent while its workspace leads to a folder JClaw"
                + " keeps from it or to another agent's workspace, or to one that holds either.\n\n"
                + "How to retry: Do not retry. Tell the operator what to change, as above: commands run again once it is"
                + " done.", result, agent.name);
        assertEquals(before, filesIn(behind), "a refused command leaves nothing behind");
    }

    @Test
    void aCustomAgentWhoseWorkspaceIsALinkIntoAHiddenFolderIsRefused() throws IOException {
        for (var hidden : List.of(WorkspaceFiles.skillStagingRoot(), WorkspaceFiles.mcpRunnerFilesRoot())) {
            var behind = holdingAKey(hidden.resolve("vault"));
            var link = linkWorkspace(custom, behind);
            assertRefused(custom, link, hidden, behind);
        }
    }

    @Test
    void aCustomAgentWhoseWorkspaceIsALinkToTheHiddenFolderItselfIsRefused() throws IOException {
        var hidden = holdingAKey(WorkspaceFiles.skillStagingRoot());
        assertRefused(custom, linkWorkspace(custom, hidden), hidden, hidden);
    }

    @Test
    void aBackgroundCommandOfSuchAnAgentIsRefusedToo() throws IOException {
        var hidden = WorkspaceFiles.mcpRunnerFilesRoot();
        var behind = holdingAKey(hidden.resolve("vault"));
        var args = JsonParser.parseString(arguments(READ_AND_WRITE)).getAsJsonObject();
        args.addProperty("background", true);
        assertRefused(custom, args.toString(), linkWorkspace(custom, behind), hidden, behind);
    }

    /** A copy a subagent_spawn makes works in its root's workspace, so the link it is told of is the root's. */
    @Test
    void aCopyOfACustomAgentIsRefusedNamingTheWorkspaceItShares() throws IOException {
        var copy = AgentService.create(AGENT + "-sub-1", "openrouter", "gpt-4.1", null, null, false, custom);
        var hidden = WorkspaceFiles.mcpRunnerFilesRoot();
        var behind = holdingAKey(hidden.resolve("vault"));
        assertRefused(copy, linkWorkspace(custom, behind), hidden, behind);
    }

    @Test
    void theMainAgentUnderTheShellSandboxIsRefusedThereToo() throws IOException {
        ConfigService.set(HarnessSandbox.SHELL_SANDBOX_KEY, "true");
        for (var hidden : List.of(WorkspaceFiles.skillStagingRoot(), WorkspaceFiles.mcpRunnerFilesRoot())) {
            var behind = holdingAKey(hidden.resolve("vault"));
            var link = linkWorkspace(main(), behind);
            assertRefused(main(), link, hidden, behind);
        }
    }

    /** That folder holds hidden ones for the Main Agent, and is one itself for a custom agent. */
    @Test
    void aWorkspaceThatIsALinkToTheFolderOfAllWorkspacesIsRefused() throws IOException {
        ConfigService.set(HarnessSandbox.SHELL_SANDBOX_KEY, "true");
        holdingAKey(workspaces);
        var here = Path.of(".");
        assertRefusedHolding(main(), linkWorkspace(main(), here), WorkspaceFiles.skillStagingRoot(), workspaces);
        assertRefused(custom, linkWorkspace(custom, here), workspaces, workspaces);
    }

    /** The shared skills folder is hidden from a custom agent alone. */
    @Test
    void aCustomAgentWhoseWorkspaceIsALinkToTheSharedSkillsFolderOrTheOneAroundItIsRefused() throws IOException {
        var library = workspaces.resolve("library");
        var skills = library.resolve("skills");
        Play.configuration.setProperty(SKILLS_PATH_KEY, skills.toString());
        var behind = holdingAKey(skills.resolve("greeter"));
        assertRefused(custom, linkWorkspace(custom, behind), skills, behind);

        holdingAKey(library);
        assertRefusedHolding(custom, linkWorkspace(custom, library), skills, library);
    }

    @Test
    void aWorkspaceThatIsALinkToAHomeFoldersSecretsOrToThatHomeFolderIsRefused() throws IOException {
        ConfigService.set(HarnessSandbox.SHELL_SANDBOX_KEY, "true");
        var home = holdingAKey(workspaces.resolve("home"));
        var secrets = holdingAKey(home.resolve(".ssh"));
        System.setProperty("user.home", home.toString());
        for (var agent : List.of(custom, main())) {
            assertRefused(agent, linkWorkspace(agent, secrets), secrets, secrets);
            assertRefusedHolding(agent, linkWorkspace(agent, home), secrets, home);
        }
    }

    @Test
    void aCommandRunsAgainOnceTheLinkIsARealFolder() throws IOException {
        assumeWorkingSandbox();
        var behind = holdingAKey(WorkspaceFiles.mcpRunnerFilesRoot().resolve("vault"));
        var link = linkWorkspace(custom, behind);
        assertRefused(custom, link, behind.getParent(), behind);

        Files.delete(link);
        assertReadsAndWrites(custom, holdingAKey(link));
    }

    @Test
    @EnabledOnOs({OS.MAC, OS.LINUX})
    void aWorkspaceThatIsALinkToAnOrdinaryFolderWorks() throws IOException {
        assumeWorkingSandbox();
        ConfigService.set(HarnessSandbox.SHELL_SANDBOX_KEY, "true");
        var copy = AgentService.create(AGENT + "-sub-1", "openrouter", "gpt-4.1", null, null, false, custom);
        var customs = holdingAKey(workspaces.resolve("projects/custom"));
        var mains = holdingAKey(workspaces.resolve("projects/main"));
        linkWorkspace(custom, customs);
        linkWorkspace(main(), mains);
        for (var agent : List.of(custom, copy)) assertReadsAndWrites(agent, customs);
        assertReadsAndWrites(main(), mains);
    }

    private static Agent another(String name) {
        return AgentService.create(name, "openrouter", "gpt-4.1");
    }

    @Test
    void aCustomAgentWhoseWorkspaceIsALinkIntoAnotherAgentsIsRefused() throws IOException {
        var other = another("jf1569-other");
        for (var owner : List.of(main(), other)) {
            var theirs = holdingAKey(workspaces.resolve(owner.name));
            for (var behind : List.of(theirs, holdingAKey(theirs.resolve("notes/private")))) {
                assertRefusedInto(custom, linkWorkspace(custom, behind), owner.name, theirs, behind);
            }
        }
    }

    @Test
    void theMainAgentUnderTheShellSandboxIsRefusedAnotherAgentsWorkspaceToo() throws IOException {
        ConfigService.set(HarnessSandbox.SHELL_SANDBOX_KEY, "true");
        var theirs = holdingAKey(workspaces.resolve(custom.name));
        for (var behind : List.of(theirs, holdingAKey(theirs.resolve("notes/private")))) {
            assertRefusedInto(main(), linkWorkspace(main(), behind), custom.name, theirs, behind);
        }
    }

    /** A copy works in its root's workspace: refused where that is a link to another's, and no stranger to it otherwise. */
    @Test
    void aCopyIsJudgedByTheWorkspaceItShares() throws IOException {
        var copy = AgentService.create(AGENT + "-sub-1", "openrouter", "gpt-4.1", null, null, false, custom);
        var theirs = holdingAKey(workspaces.resolve(Agent.MAIN_AGENT_NAME));
        assertRefusedInto(copy, linkWorkspace(custom, theirs), Agent.MAIN_AGENT_NAME, theirs, theirs);

        assumeWorkingSandbox();
        Files.delete(workspaces.resolve(custom.name));
        assertReadsAndWrites(copy, holdingAKey(workspaces.resolve(custom.name)));
    }

    /** An agent's workspace is where its files are, so the folder behind its own link is no other agent's to open. */
    @Test
    void aWorkspaceLinkedToTheFolderAnotherAgentsLinkLeadsToIsRefused() throws IOException {
        var files = holdingAKey(workspaces.resolve("projects/main"));
        var mains = linkWorkspace(main(), files);
        for (var target : List.of(files, mains)) {
            assertRefusedInto(custom, linkWorkspace(custom, target), Agent.MAIN_AGENT_NAME, files, files);
        }
        ConfigService.set(HarnessSandbox.SHELL_SANDBOX_KEY, "true");
        assertRefusedInto(main(), mains, custom.name, files, files);

        assumeWorkingSandbox();
        deleteTree(workspaces.resolve(custom.name));
        assertReadsAndWrites(main(), files);
    }

    @Test
    void aWorkspaceLinkedToAFolderThatHoldsAnotherAgentsIsRefusedAndOneBesideItWorks() throws IOException {
        var projects = holdingAKey(workspaces.resolve("projects"));
        var mains = holdingAKey(projects.resolve("main"));
        linkWorkspace(main(), mains);
        assertRefusedSaying(workspaces.resolve(custom.name) + ", the agent's workspace, leads through a link to " + projects
                + ", which holds " + mains + ", the workspace of the agent main. Replace the link with a real folder", custom,
                arguments(READ_AND_WRITE), linkWorkspace(custom, projects).toRealPath());

        assumeWorkingSandbox();
        var beside = holdingAKey(projects.resolve("custom"));
        linkWorkspace(custom, beside);
        assertReadsAndWrites(custom, beside);
    }

    private void assertRefusedTo(Agent agent, Path behind, String whatIsThere) throws IOException {
        var link = linkWorkspace(agent, behind);
        assertRefusedSaying(link + ", the agent's workspace, leads through a link to " + behind + ", " + whatIsThere
                + ". Replace the link with a real folder", agent, arguments(READ_AND_WRITE), behind);
    }

    /** The other agent's workspace is a link to a second link here, which a command beside that one could lead elsewhere. */
    @Test
    void aWorkspaceLinkedToAFolderWhereAnotherAgentsCouldBeReplacedIsRefusedAndOneBesideItWorks() throws IOException {
        ConfigService.set(HarnessSandbox.SHELL_SANDBOX_KEY, "true");
        var files = holdingAKey(workspaces.resolve("files"));
        var way = holdingAKey(files.resolve("way"));
        var theirs = holdingAKey(workspaces.resolve("homes/theirs"));
        Files.createSymbolicLink(way.resolve("current"), theirs);
        var bothWays = List.of(List.of(custom, main()), List.of(main(), custom));
        for (var agents : bothWays) {
            var agent = agents.getFirst();
            var other = agents.getLast();
            var named = linkWorkspace(other, way.resolve("current"));
            for (var behind : List.of(way, files)) {
                assertRefusedTo(agent, behind, "where " + theirs + ", the workspace of the agent " + other.name
                        + ", could be replaced");
            }
            assertEquals(theirs, named.toRealPath());
        }

        assumeWorkingSandbox();
        var beside = holdingAKey(files.resolve("beside"));
        for (var agents : bothWays) {
            linkWorkspace(agents.getLast(), way.resolve("current"));
            linkWorkspace(agents.getFirst(), beside);
            assertReadsAndWrites(agents.getFirst(), beside);
        }
    }

    /** A command that made the folder would make the other agent's workspace, with what it left there. */
    @Test
    void aWorkspaceLinkedToAFolderWhereAnotherAgentsIsNotMadeYetIsRefusedAndOneBesideItWorks() throws IOException {
        ConfigService.set(HarnessSandbox.SHELL_SANDBOX_KEY, "true");
        var files = holdingAKey(workspaces.resolve("files"));
        var group = holdingAKey(files.resolve("group"));
        var theirs = group.resolve("deeper/theirs");
        var bothWays = List.of(List.of(custom, main()), List.of(main(), custom));
        for (var agents : bothWays) {
            var agent = agents.getFirst();
            var other = agents.getLast();
            linkWorkspace(other, theirs);
            for (var behind : List.of(group, files)) {
                assertRefusedTo(agent, behind, "which holds " + theirs + ", the workspace of the agent " + other.name);
            }
        }

        assumeWorkingSandbox();
        var beside = holdingAKey(files.resolve("beside"));
        for (var agents : bothWays) {
            linkWorkspace(agents.getLast(), theirs);
            linkWorkspace(agents.getFirst(), beside);
            assertReadsAndWrites(agents.getFirst(), beside);
        }
    }

    /** Else one agent's broken link would stop every other agent whose workspace is a link. */
    @Test
    void anAgentWhoseOwnLinkGivesItNoFolderStopsNoOther() throws IOException {
        assumeWorkingSandbox();
        var files = holdingAKey(workspaces.resolve("projects/custom"));
        linkWorkspace(custom, files);
        for (var nowhere : List.of(Path.of("."), Path.of("missing"), workspaces.getParent(), Path.of("main"))) {
            linkWorkspace(main(), nowhere);
            assertReadsAndWrites(custom, files);
        }
    }

    /** A rename takes the folder along, so what is made at the old name later is nobody's workspace. */
    @Test
    void aRenamedAgentsWorkspaceIsRefusedAtItsNewNameAlone() throws IOException {
        var other = another("jf1569-before");
        holdingAKey(workspaces.resolve("jf1569-before"));
        AgentService.update(other, "jf1569-after", other.modelProvider, other.modelId, true);
        var moved = workspaces.resolve("jf1569-after");
        assertRefusedInto(custom, linkWorkspace(custom, moved), "jf1569-after", moved, moved);

        assumeWorkingSandbox();
        var madeLater = holdingAKey(workspaces.resolve("jf1569-before"));
        linkWorkspace(custom, madeLater);
        assertReadsAndWrites(custom, madeLater);
    }

    /** JClaw deletes the folder with the agent; one that stays is what a new agent of that name would take as it is. */
    @Test
    void aDeletedAgentsFolderThatIsStillThereIsAnOrdinaryFolder() throws IOException {
        var other = another("jf1569-deleted");
        var folder = holdingAKey(workspaces.resolve(other.name));
        linkWorkspace(custom, folder);
        assertRefusedInto(custom, workspaces.resolve(custom.name), other.name, folder, folder);

        assumeWorkingSandbox();
        AgentService.delete(other);
        assertReadsAndWrites(custom, folder);
    }

    /** A subagent works in its root's workspace, so a folder of its own name holds no agent's files. */
    @Test
    void aFolderNamedAfterASubagentIsAnOrdinaryFolder() throws IOException {
        assumeWorkingSandbox();
        ConfigService.set(HarnessSandbox.SHELL_SANDBOX_KEY, "true");
        var copy = AgentService.create(AGENT + "-sub-1", "openrouter", "gpt-4.1", null, null, false, custom);
        var folder = holdingAKey(workspaces.resolve(copy.name));
        linkWorkspace(main(), folder);
        assertReadsAndWrites(main(), folder);
    }

    /** For a caller that starts no shell, whose folder may lie anywhere and need not exist yet. */
    @Test
    void theOtherAgentsWorkspaceIsNamedForAnyFolderInItOrAroundIt() throws IOException {
        var own = WorkspaceFiles.workspacePathAsNamed(custom.name);
        var mains = new WorkspaceFiles.AgentWorkspace("main", holdingAKey(workspaces.resolve("main")));
        for (var folder : List.of(mains.folder(), mains.folder().resolve("not/made/yet"), workspaces,
                workspaces.getParent())) {
            assertEquals(mains, HarnessSandbox.otherAgentsWorkspace(folder, own), folder.toString());
        }
        for (var folder : List.of(own, own.resolve("coding/run"), workspaces.resolve("main-2"),
                folderIn("tmp/test-linked-workspace"))) {
            assertNull(HarnessSandbox.otherAgentsWorkspace(folder, own), folder.toString());
        }
    }

    /** The links may lie anywhere: only where they end, made or not, tells whether there is a workspace to replace. */
    @Test
    void theOtherAgentsWorkspaceIsNamedForAFolderThatHoldsALinkOnTheWayThereOrItsPlaceNotMadeYet() throws IOException {
        var own = WorkspaceFiles.workspacePathAsNamed(custom.name);
        var existing = holdingAKey(workspaces.resolve("homes/main"));
        for (var way : List.of(holdingAKey(workspaces.resolve("files/way")), folderIn("tmp/test-linked-workspace"))) {
            linkWorkspace(main(), way.resolve("current"));
            for (var theirs : List.of(existing, workspaces.resolve("homes/group/main"))) {
                Files.deleteIfExists(way.resolve("current"));
                Files.createSymbolicLink(way.resolve("current"), theirs);
                var mains = new WorkspaceFiles.AgentWorkspace(Agent.MAIN_AGENT_NAME, theirs);
                for (var folder : List.of(way, theirs, theirs.resolve("not/made/yet"), theirs.getParent())) {
                    assertEquals(mains, HarnessSandbox.otherAgentsWorkspace(folder, own), folder.toString());
                }
                for (var folder : List.of(way.resolve("beside"), theirs.resolveSibling("beside"))) {
                    assertNull(HarnessSandbox.otherAgentsWorkspace(folder, own), folder.toString());
                }
            }
            for (var nobodys : List.of(workspaces, workspaces.resolveSibling("missing"))) {
                Files.delete(way.resolve("current"));
                Files.createSymbolicLink(way.resolve("current"), nobodys);
                assertNull(HarnessSandbox.otherAgentsWorkspace(way, own), nobodys.toString());
            }
        }
    }

    /** A link that leads out of the workspaces folder, or to it, gives its agent no folder, so none there is that agent's. */
    @Test
    void aFolderAnAgentsLinkLeadsToOutsideTheWorkspacesFolderIsNobodys() throws IOException {
        var own = WorkspaceFiles.workspacePathAsNamed(custom.name);
        var outside = holdingAKey(folderIn("tmp/test-linked-workspace"));
        linkWorkspace(main(), outside);
        for (var folder : List.of(outside, outside.resolve("coding/run"))) {
            assertNull(HarnessSandbox.otherAgentsWorkspace(folder, own), folder.toString());
        }

        linkWorkspace(main(), workspaces);
        assertNull(HarnessSandbox.otherAgentsWorkspace(workspaces, own));
    }

    /** Its row may spell the name in another letter case ({@code Agent.isMain}), which on macOS opens the same folder. */
    @Test
    void theMainAgentUnderAnotherSpellingOfItsNameIsNoStrangerToItself() throws IOException {
        assumeWorkingSandbox();
        ConfigService.set(HarnessSandbox.SHELL_SANDBOX_KEY, "true");
        var renamed = another("MAIN");
        var files = holdingAKey(workspaces.resolve("projects/main"));
        linkWorkspace(renamed, files);
        assertReadsAndWrites(renamed, files);
        assertEquals(files, Objects.requireNonNull(HarnessSandbox.otherAgentsWorkspace(files,
                WorkspaceFiles.workspacePathAsNamed(custom.name))).folder());
    }

    /**
     * macOS shows the volume of the home folders at a second path, which stays another real path of the same folder. No
     * shell gets that far through one, since {@code WorkspaceFiles.workspacePath} takes it as outside the workspaces folder.
     */
    @Test
    @EnabledOnOs(OS.MAC)
    void aSecondPathToAnAgentsWorkspaceIsThatWorkspace() throws IOException {
        var own = WorkspaceFiles.workspacePathAsNamed(custom.name);
        var projects = holdingAKey(workspaces.resolve("projects"));
        var mains = new WorkspaceFiles.AgentWorkspace(Agent.MAIN_AGENT_NAME, holdingAKey(projects.resolve("main")));
        linkWorkspace(main(), mains.folder());
        var second = Path.of("/System/Volumes/Data" + mains.folder());
        assertEquals(second, second.toRealPath());

        for (var folder : List.of(second, second.resolve("not/made/yet"), second.getParent())) {
            assertEquals(mains, HarnessSandbox.otherAgentsWorkspace(folder, own), folder.toString());
        }
        assertNull(HarnessSandbox.otherAgentsWorkspace(Path.of("/System/Volumes/Data" + own), own));
    }

    /** macOS opens a name in another letter case or Unicode form, whichever of the link, the folder and the agent has it. */
    @Test
    @EnabledOnOs(OS.MAC)
    void anotherSpellingOfAnAgentsWorkspaceIsThatWorkspace() throws IOException {
        var composed = "jf1569-\u00fcber";
        another(composed);
        var theirs = holdingAKey(workspaces.resolve(composed));
        for (var spelling : List.of("JF1569-\u00dcBER", "jf1569-u\u0308ber", "Jf1569-U\u0308ber")) {
            assertRefusedInto(custom, linkWorkspace(custom, workspaces.resolve(spelling)), composed, theirs.toRealPath(),
                    theirs);
        }

        another("jf1569-lower");
        deleteTree(workspaces.resolve("jf1569-lower"));
        var upper = holdingAKey(workspaces.resolve("JF1569-LOWER"));
        assertRefusedInto(custom, linkWorkspace(custom, upper), "jf1569-lower", upper, upper);
    }

    @Test
    @EnabledOnOs({OS.MAC, OS.LINUX})
    void aWorkspaceBelowAHiddenFolderWorksAsWrittenAndAsALinkToAFolderBesideIt() throws IOException {
        assumeWorkingSandbox();
        ConfigService.set(HarnessSandbox.SHELL_SANDBOX_KEY, "true");
        workspaces = keepWorkspacesIn(folderIn("logs").resolve("workspace"));
        for (var agent : List.of(custom, main())) {
            assertReadsAndWrites(agent, holdingAKey(workspaces.resolve(agent.name)));

            var ordinary = holdingAKey(workspaces.resolve(agent.name + "-files"));
            linkWorkspace(agent, ordinary);
            assertReadsAndWrites(agent, ordinary);
        }
    }

    /** Below a hidden folder, a link to another hidden one is still a way into it. */
    @Test
    void aWorkspaceBelowAHiddenFolderThatIsALinkIntoAnotherIsRefused() throws IOException {
        workspaces = keepWorkspacesIn(folderIn("logs").resolve("workspace"));
        var hidden = WorkspaceFiles.mcpRunnerFilesRoot();
        var behind = holdingAKey(hidden.resolve("vault"));
        assertRefused(custom, linkWorkspace(custom, behind), hidden, behind);
    }

    @Test
    @EnabledOnOs({OS.MAC, OS.LINUX})
    void aWorkspaceInAHomeFolderReachedThroughALinkIntoAHiddenFolderWorks() throws IOException {
        assumeWorkingSandbox();
        ConfigService.set(HarnessSandbox.SHELL_SANDBOX_KEY, "true");
        var home = Files.createDirectories(folderIn("logs").resolve("home"));
        var address = Files.createSymbolicLink(folderIn("tmp/test-linked-workspace").resolve("home"), home);
        System.setProperty("user.home", address.toString());
        workspaces = keepWorkspacesIn(address.resolve("jclaw/workspace"));
        for (var agent : List.of(custom, main())) {
            assertReadsAndWrites(agent, holdingAKey(workspaces.resolve(agent.name)));
        }
    }

    private static HarnessSandbox.ConfinedShell wrapped(boolean keyed, Path workspace) {
        var argv = List.of("true");
        return keyed ? HarnessSandbox.wrapKeyConfinedShell(argv, workspace.toFile(), true, Map.of())
                : HarnessSandbox.wrapCustomAgentShell(argv, workspace.toFile(), Map.of());
    }

    /** The lines of {@code confined}'s arguments that name {@code folder}. */
    private static List<String> naming(Path folder, HarnessSandbox.ConfinedShell confined) {
        return confined.argv().stream().flatMap(String::lines).filter(line -> line.contains(folder.toString())).toList();
    }

    private static String replaced(Path workspace) {
        return workspace + ", the agent's workspace, was replaced with a link while the command started";
    }

    /** By then the workspace's links were followed and the folder judged, so a link there is a stranger's. */
    @Test
    void aLinkPutInPlaceOfTheWorkspaceWhileACommandStartsIsNotFollowed() throws Exception {
        assumeWorkingSandbox();
        ConfigService.set(HarnessSandbox.SHELL_SANDBOX_KEY, "true");
        var outside = holdingAKey(folderIn("tmp/test-linked-workspace"));
        removeTempFolderOf(workspaces.resolve(AGENT));
        var refusal = ShellExecTool.class.getDeclaredMethod("sandboxRefusal", String.class, ShellExecTool.Confinement.class,
                HarnessSandbox.SandboxUnavailableException.class);
        refusal.setAccessible(true);
        for (var target : List.of(outside, Play.applicationPath.toPath(), holdingAKey(workspaces.resolve("shared")),
                workspaces.resolve("missing"))) {
            for (boolean keyed : List.of(false, true)) {
                var link = linkWorkspace(custom, target);
                var e = assertThrows(HarnessSandbox.SandboxUnavailableException.class, () -> wrapped(keyed, link),
                        "keyed " + keyed + ", a link to " + target);

                assertEquals(replaced(link), e.getMessage());
                assertEquals("Error: `ls` did not run: " + replaced(link) + ".\n\n"
                        + "What to check: Nothing is wrong with the command. Another program is changing the folder this"
                        + " agent works in, and JClaw opens no folder it has not checked.\n\n"
                        + "How to retry: Send the same command again. If it keeps failing the same way, tell the operator.",
                        refusal.invoke(null, "ls", keyed ? ShellExecTool.Confinement.KEY
                                : ShellExecTool.Confinement.CUSTOM_AGENT, e));
            }
        }
    }

    /** However often a link takes the workspace's place while the wrap runs. No shell starts: the arguments are read. */
    @Test
    @EnabledOnOs({OS.MAC, OS.LINUX})
    void aWrapsArgumentsNeverNameTheFolderASwappedLinkLeadsTo() throws Exception {
        assumeWorkingSandbox();
        ConfigService.set(HarnessSandbox.SHELL_SANDBOX_KEY, "true");
        var behind = holdingAKey(WorkspaceFiles.mcpRunnerFilesRoot().resolve("vault"));
        var workspace = Files.createDirectories(workspaces.resolve(AGENT));
        removeTempFolderOf(workspace);
        var stop = new AtomicBoolean();
        var swaps = CompletableFuture.runAsync(() -> swapUntil(stop, workspace, behind));
        try {
            for (boolean keyed : List.of(false, true)) {
                int started = 0;
                int refused = 0;
                for (int i = 0; i < 5_000 && (started < 20 || refused < 20); i++) {
                    try {
                        assertEquals(List.of(), naming(behind, wrapped(keyed, workspace)), "keyed " + keyed);
                        started++;
                    } catch (HarnessSandbox.SandboxUnavailableException e) {
                        assertEquals(replaced(workspace), e.getMessage());
                        refused++;
                    }
                }
                assertTrue(started > 0 && refused > 0, "keyed " + keyed + ": started " + started + ", refused " + refused);
            }
        } finally {
            stop.set(true);
            swaps.handle((_, _) -> null).get(30, TimeUnit.SECONDS);
        }
        swaps.get();
    }

    /** Puts a link to {@code target} in {@code workspace}'s place and the folder back, in turn, until {@code stop}. */
    private void swapUntil(AtomicBoolean stop, Path workspace, Path target) {
        var aside = workspaces.resolve("aside");
        try {
            while (!stop.get()) {
                Files.move(workspace, aside, StandardCopyOption.ATOMIC_MOVE);
                Files.createSymbolicLink(workspace, target);
                Files.delete(workspace);
                Files.move(aside, workspace, StandardCopyOption.ATOMIC_MOVE);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
