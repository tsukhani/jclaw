import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import jobs.ToolRegistrationJob;
import llm.ProviderRegistry;
import models.Agent;
import models.SubagentRun;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import play.Play;
import play.db.jpa.JPA;
import play.test.Fixtures;
import services.AcpCapabilityCatalog;
import services.AgentService;
import services.ConfigService;
import services.ConversationService;
import services.EventLogger;
import services.JavaRuntimeService;
import services.SubagentRegistry;
import services.Tx;
import services.WorkspaceFiles;
import services.database.DatabaseService;
import tools.HarnessSandbox;
import tools.LockedMountCheck;
import tools.SubagentSpawnTool;
import utils.TestJvm;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * JF-1545: under {@code subagent.acp.sandbox}, where a link may lead a coding run's folder, and what that folder may hold
 * and lie in, with or without one (JF-1574). JClaw's application folder is a stand-in here, beside a folder of the operator's own, so
 * no run writes in the checkout's {@code bin/} or {@code .git}.
 */
class CodingRunFolderLinkTest extends TransactionalUnitTest {

    private static final String WORKSPACE_PATH_KEY = "jclaw.workspace.path";
    private static final String WORKED = "jf1545-key\nwrote";
    private static final String NEW_FOLDER = "{\"task\":\"read it\",\"runtime\":\"acp\"}";

    private File checkout;
    private File play;
    private String savedWorkspaces;
    private String userHome;
    /** Holds {@link #jclaw} and {@link #ordinary}, under the checkout: a Linux run has a {@code /tmp} of its own. */
    private Path base;
    private Path jclaw;
    private Path ordinary;
    /** Beside {@link #base}, since a run is refused a folder that holds the home folder whatever else is in it. */
    private Path home;
    /** The channel of the chat {@link #spawn} starts a run from. */
    private String channel = "web";

    @BeforeEach
    void setUp() throws Exception {
        Fixtures.deleteDatabase();
        EventLogger.clear();
        ConfigService.clearCache();
        ShellSandboxDefaults.reset();
        ProviderRegistry.refresh();
        new ToolRegistrationJob().doJob();
        ConfigService.set(HarnessSandbox.ACP_SANDBOX_KEY, "true");
        ConfigService.set(SubagentSpawnTool.ACP_COMMAND_KEY, "/bin/sh harness.sh");
        ConfigService.set(SubagentSpawnTool.ACP_HARNESS_KEY, "generic");
        ConfigService.set(SubagentSpawnTool.ACP_MODE_KEY, "json");

        checkout = Play.applicationPath;
        play = Play.frameworkPath;
        savedWorkspaces = Play.configuration.getProperty(WORKSPACE_PATH_KEY);
        userHome = System.getProperty("user.home");
        var own = Files.createDirectories(checkout.toPath()
                .resolve("tmp/test-coding-run-folder-link/" + TestJvm.number() + "/" + UUID.randomUUID())).toRealPath();
        base = Files.createDirectory(own.resolve("base"));
        home = Files.createDirectory(own.resolve("home"));
        jclaw = Files.createDirectory(base.resolve("jclaw"));
        ordinary = holdingAHarness(base.resolve("ordinary"));
        for (var name : List.of(".git", "data")) Files.createDirectory(jclaw.resolve(name));
        holdingAHarness(jclaw.resolve("bin"));
        Play.applicationPath = jclaw.toFile();
    }

    @AfterEach
    void tearDown() throws Exception {
        Play.applicationPath = checkout;
        Play.frameworkPath = play;
        Play.configuration.setProperty(WORKSPACE_PATH_KEY, savedWorkspaces);
        DatabaseService.backupsDirForTest = null;
        JavaRuntimeService.setEnvironmentForTest(null);
        System.setProperty("user.home", userHome);
        AcpCapabilityCatalog.clearLaunchCommandsForTest();
        for (var key : List.of(HarnessSandbox.ACP_SANDBOX_KEY, SubagentSpawnTool.ACP_WORKDIR_KEY)) ConfigService.set(key, "");
        ShellSandboxDefaults.reset();
        EventLogger.clear();
        deleteTree(base.getParent());
    }

    /** {@code folder}, made with the stand-in harness every run starts in its own folder and the file it reads. */
    private static Path holdingAHarness(Path folder) throws Exception {
        Files.createDirectories(folder);
        Files.writeString(folder.resolve("harness.sh"),
                "cat > /dev/null\necho \"$(cat key.txt)\"\n{ echo mine > new.txt; } 2>/dev/null && echo wrote\n");
        Files.writeString(folder.resolve("key.txt"), "jf1545-key\n");
        return folder;
    }

    private static void deleteTree(Path root) throws Exception {
        try (var walk = Files.walk(root)) {
            for (var p : walk.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
        }
    }

    private static List<Path> allIn(Path folder) throws Exception {
        try (var walk = Files.walk(folder)) {
            return walk.sorted().toList();
        }
    }

    private static void assumeASandbox() {
        var ready = HarnessSandbox.availability();
        assumeTrue(ready.available(), "no working sandbox here: " + ready.reason());
    }

    private static String inFolder(String name) {
        return "{\"task\":\"read it\",\"runtime\":\"acp\",\"folder\":\"" + name + "\"}";
    }

    private static String changesTheProgram(Path named, Path behind, Path program) {
        return "sandbox: " + named + ", the folder the coding run would work in, leads through a link to " + behind
                + ", where the run could change JClaw's own program in " + program
                + ". Replace the link with a real folder, and start the run again";
    }

    private static String leadsIntoHidden(Path named, Path hidden) {
        return "sandbox: " + named + ", the folder the coding run would work in, leads through a link into " + hidden
                + ", which a confined run may not read. Replace the link with a real folder, and start the run again";
    }

    /** {@code request}'s run ends refused with {@code reason}, having changed nothing on disk and recorded no folder. */
    private void assertRefusedLeavingNothing(String request, String reason) throws Exception {
        assertEquals(reason, assertRefusedLeavingNothing(request));
    }

    private String assertRefusedLeavingNothing(String request) throws Exception {
        var before = allIn(base);
        var run = spawn("jf1545-" + UUID.randomUUID(), request);

        assertEquals("FAILED", run.get("status").getAsString(), run.toString());
        assertEquals(before, allIn(base), "the refused run left something behind: " + run);
        JPA.em().clear();
        assertNull(((SubagentRun) SubagentRun.findById(run.get("run_id").getAsLong())).workdir);
        return run.get("error").getAsString();
    }

    /**
     * As {@link #assertRefusedLeavingNothing(String, String)}, and {@code parent}, the folder the run's own would be made
     * in, was not even touched: one made there and removed again leaves a new time on it.
     */
    private void assertRefusedMakingNothingIn(Path parent, String request, String reason) throws Exception {
        assertEquals(reason, assertRefusedMakingNothingIn(parent, request));
    }

    private String assertRefusedMakingNothingIn(Path parent, String request) throws Exception {
        var longAgo = FileTime.from(Instant.parse("2001-02-03T04:05:06Z"));
        Files.setLastModifiedTime(parent, longAgo);
        var reason = assertRefusedLeavingNothing(request);
        assertEquals(longAgo, Files.getLastModifiedTime(parent), "something was made in " + parent + " and removed again");
        return reason;
    }

    private void assertWorks(Path parent, String folder, Path worksIn) throws Exception {
        ConfigService.set(SubagentSpawnTool.ACP_WORKDIR_KEY, parent.toString());
        var run = spawn("jf1545-" + UUID.randomUUID(), inFolder(folder));

        assertEquals("COMPLETED", run.get("status").getAsString(), run.toString());
        assertEquals(WORKED, run.get("reply").getAsString().strip());
        assertEquals("mine\n", Files.readString(worksIn.resolve("new.txt")));
    }

    @Test
    void aConfinedRunWhoseOwnFolderIsALinkIntoJClawsProgramFoldersIsRefused() throws Exception {
        assumeASandbox();
        var tools = Files.createSymbolicLink(base.resolve("tools"), jclaw.resolve("bin"));
        ConfigService.set(SubagentSpawnTool.ACP_WORKDIR_KEY, base.toString());

        assertRefusedLeavingNothing(inFolder("tools"), changesTheProgram(tools, jclaw.resolve("bin"), jclaw));
    }

    @Test
    void aConfinedRunWhoseAgentsCodingFolderIsALinkToJClawsFolderIsRefused() throws Exception {
        assumeASandbox();
        ConfigService.set(SubagentSpawnTool.ACP_WORKDIR_KEY, "");
        var agent = "jf1545-parent-" + UUID.randomUUID();
        var workspace = Files.createDirectories(AgentService.workspacePath(agent));
        try {
            var coding = Files.createSymbolicLink(workspace.resolve("coding"), jclaw);
            var run = spawn(agent, inFolder("bin"));

            assertEquals("FAILED", run.get("status").getAsString(), run.toString());
            assertEquals(changesTheProgram(coding.resolve("bin"), jclaw.resolve("bin"), jclaw), run.get("error").getAsString());
            assertFalse(Files.exists(jclaw.resolve("bin/new.txt")), "the run wrote in JClaw's bin/");
        } finally {
            deleteTree(workspace);
        }
    }

    @Test
    void aConfinedRunWhoseFolderIsALinkToOneThatHoldsJClawIsRefused() throws Exception {
        assumeASandbox();
        holdingAHarness(base);
        var up = Files.createSymbolicLink(base.resolve("up"), base.getParent());
        ConfigService.set(SubagentSpawnTool.ACP_WORKDIR_KEY, up.toString());

        assertRefusedLeavingNothing(inFolder(base.getFileName().toString()),
                changesTheProgram(up.resolve(base.getFileName()), base, jclaw));
    }

    /** {@code folder} by the other name macOS has for it, which resolving a link to it keeps. */
    private static Path underTheDataVolume(Path folder) {
        var otherName = Path.of("/System/Volumes/Data" + folder);
        assumeTrue(Files.exists(otherName), "this Mac has no such name for " + folder);
        return otherName;
    }

    @Test
    @EnabledOnOs(OS.MAC)
    void aConfinedRunWhoseFolderIsALinkIntoJClawsFolderUnderTheDataVolumesNameIsRefused() throws Exception {
        assumeASandbox();
        var code = Files.createSymbolicLink(base.resolve("code"), underTheDataVolume(jclaw));
        ConfigService.set(SubagentSpawnTool.ACP_WORKDIR_KEY, code.toString());

        for (var folder : List.of("bin", "not-made-yet")) {
            assertRefusedMakingNothingIn(jclaw, inFolder(folder),
                    changesTheProgram(code.resolve(folder), jclaw.resolve(folder), jclaw));
        }
    }

    @Test
    @EnabledOnOs(OS.MAC)
    void aConfinedRunWhoseFolderIsALinkIntoAHiddenFolderUnderTheDataVolumesNameIsRefused() throws Exception {
        assumeASandbox();
        System.setProperty("user.home", home.toString());
        var ssh = Files.createDirectory(home.resolve(".ssh"));
        var keys = Files.createSymbolicLink(base.resolve("keys"), underTheDataVolume(ssh));
        ConfigService.set(SubagentSpawnTool.ACP_WORKDIR_KEY, keys.toString());
        assertRefusedMakingNothingIn(ssh, inFolder("authorized_keys"), "sandbox: " + keys.resolve("authorized_keys")
                + ", the folder the coding run would work in, is or lies in " + ssh + " (links on the way: " + keys + "), a place"
                + " for secrets that a confined run may not read. Give the run a folder of its own, such as a project folder, and"
                + " start it again");

        var staging = Files.createDirectories(WorkspaceFiles.skillStagingRoot()).toRealPath();
        var skills = Files.createSymbolicLink(base.resolve("skills"), underTheDataVolume(staging));
        ConfigService.set(SubagentSpawnTool.ACP_WORKDIR_KEY, skills.toString());
        var folder = "jf1545-" + UUID.randomUUID();
        assertRefusedLeavingNothing(inFolder(folder), leadsIntoHidden(skills.resolve(folder), staging));
        assertFalse(Files.exists(staging.resolve(folder)), "the refused run made a folder among the skills JClaw builds");
    }

    @Test
    @EnabledOnOs(OS.MAC)
    void aConfinedRunWorksInAnOrdinaryFolderUnderTheDataVolumesName() throws Exception {
        assumeASandbox();
        assertWorks(Files.createSymbolicLink(base.resolve("linked"), underTheDataVolume(base)), "ordinary", ordinary);
    }

    @Test
    @EnabledOnOs(OS.MAC)
    void aRunBehindALinkMacOsWillNotReadIsRefusedLeavingNothing() throws Exception {
        assumeASandbox();
        var coding = Files.createSymbolicLink(base.resolve("coding"), jclaw.resolve(".git"));
        assertEquals(0, new ProcessBuilder("/bin/chmod", "-h", "000", coding.toString()).start().waitFor());
        assertRefusedForALinkNothingFollows(coding);
    }

    /** Java alone resolves such a link, to a second name for the hidden folder that a call given it by path would open. */
    @Test
    @EnabledOnOs(OS.MAC)
    void aRunBehindALinkWithMacOssNoFollowPrefixOrInAFolderWrittenWithItIsRefusedLeavingNothing() throws Exception {
        assumeASandbox();
        var hidden = Path.of("/.nofollow" + jclaw.resolve(".git"));
        assertTrue(Files.isSameFile(hidden, jclaw.resolve(".git")), "this Mac gives " + hidden + " another meaning");
        assertRefusedForALinkNothingFollows(Files.createSymbolicLink(base.resolve("coding"), hidden));
        assertRefusedForALinkNothingFollows(hidden);
    }

    /** The kernel follows the last of these links, whose way there is longer than the longest path it takes. */
    @Test
    void aRunBehindAChainOfLinksLongerThanAPathMayBeIsRefusedLeavingNothing() throws Exception {
        assumeASandbox();
        var chain = Files.createDirectories(checkout.toPath()
                .resolve("tmp/test-coding-run-folder-link/" + TestJvm.number() + "/chain-" + UUID.randomUUID())).toRealPath();
        try {
            var script = """
                    cd "$1" || exit 1
                    name=$(printf '%0250d' 0)
                    i=0
                    while [ $i -lt 20 ]; do
                      mkdir $name && ln -s $name/way way && cd -P $name || exit 1
                      i=$((i + 1))
                    done
                    ln -s "$2" way""";
            var made = new ProcessBuilder("/bin/sh", "-c", script, "sh", chain.toString(), jclaw.resolve(".git").toString())
                    .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
            assertEquals(0, made.waitFor(), "the chain could not be made");
            assertTrue(Files.isSameFile(chain.resolve("way"), jclaw.resolve(".git")), "the chain leads elsewhere");
            assertRefusedForALinkNothingFollows(chain.resolve("way"));
        } finally {
            // Its paths are too long for Files.walk.
            assertEquals(0, new ProcessBuilder("/bin/rm", "-rf", chain.toString()).start().waitFor());
        }
    }

    private void assertRefusedForALinkNothingFollows(Path coding) throws Exception {
        ConfigService.set(SubagentSpawnTool.ACP_WORKDIR_KEY, coding.toString());
        assertRefusedMakingNothingIn(jclaw.resolve(".git"), "{\"task\":\"commondir\",\"runtime\":\"acp\"}",
                "no folder could be created for the coding run under '" + coding + "' (a link on the way to " + coding
                        + " cannot be followed); check acp.workdir in Settings, Coding");

        var refused = assertThrows(HarnessSandbox.SandboxUnavailableException.class,
                () -> HarnessSandbox.wrap(List.of("true"), coding.toFile(), List.of(), HarnessSandbox.ACP_SANDBOX_KEY, true));
        assertEquals("sandbox: " + coding + ", the folder the coding run would work in, leads through a link that cannot be"
                + " followed, so where the run would write is not known. Replace the link with a real folder, and start the run"
                + " again", refused.getMessage());
    }

    /** Judged before any sandbox is looked for, so it is measured wherever the suite runs. */
    @Test
    void aFolderThatIsALinkToAnyFolderJClawRunsFromIsRefused() throws Exception {
        System.setProperty("user.home", home.toString());
        var framework = Play.frameworkPath.toPath().toRealPath();
        var gradle = Files.createDirectories(home.resolve(".gradle/caches")).getParent();
        var java = Path.of(System.getProperty("java.home")).toRealPath();
        Files.createDirectories(jclaw.resolve("jre/bin"));
        assertLinkRefused(jclaw, jclaw);
        assertLinkRefused(jclaw.resolve("bin"), jclaw);
        assertLinkRefused(base, jclaw);
        assertLinkRefused(framework, framework);
        assertLinkRefused(framework.resolve("framework"), framework);
        assertLinkRefused(gradle, gradle);
        assertLinkRefused(gradle.resolve("caches"), gradle);
        assertLinkRefused(java, java);
        assertLinkRefused(java.resolve("bin"), java);
        assertLinkRefused(jclaw.resolve("jre/bin"), jclaw);
    }

    /** A release up to v1.1.22 kept it there, and a start that cannot copy it into the install runs on it once more. */
    @Test
    void aJreFolderBesideJClawIsRefusedWhileItsJavaRunsFromThereAndIsAnyProjectOtherwise() throws Exception {
        assumeASandbox();
        var jre = holdingAHarness(base.resolve("jre"));
        assertWorks(base, "jre", jre);

        JavaRuntimeService.setEnvironmentForTest(new JavaRuntimeService.Environment(jclaw,
                Files.createDirectories(jre.resolve("zulu/Contents/Home")), "25.0.5", null, "", "", false));
        assertRefusedMakingNothingIn(base, inFolder("jre"), isJClawsOwn(jre, "is", jre));

        var up = Files.createSymbolicLink(base.resolve("up"), base);
        ConfigService.set(SubagentSpawnTool.ACP_WORKDIR_KEY, up.toString());
        assertRefusedMakingNothingIn(base, inFolder("jre"), changesTheProgram(up.resolve("jre"), jre, jre));
    }

    /** Of a folder that is not there yet, only its name can tell. */
    @Test
    @EnabledOnOs(OS.MAC)
    void aConfinedRunIsRefusedAFolderOfJClawsProgramNotThereYetInEverySpellingMacOsTakesForItsName() throws Exception {
        assumeASandbox();
        assumeTrue(Files.exists(base.resolve("JCLAW")), "this volume tells letter cases apart");
        System.setProperty("user.home", home.toString());
        for (var spelled : List.of(".GRADLE", ".Gradle")) {
            assertRefusedInAnotherSpelling(home, spelled, home.resolve(".gradle"));
        }
    }

    private void assertRefusedInAnotherSpelling(Path parent, String spelled, Path program) throws Exception {
        var link = Files.createSymbolicLink(base.resolve("link-" + UUID.randomUUID()), parent);
        ConfigService.set(SubagentSpawnTool.ACP_WORKDIR_KEY, link.toString());
        assertRefusedMakingNothingIn(parent, inFolder(spelled),
                changesTheProgram(link.resolve(spelled), parent.resolve(spelled), program));
    }

    private void assertLinkRefused(Path target, Path program) throws Exception {
        var link = Files.createSymbolicLink(base.resolve("link-" + UUID.randomUUID()), target);
        var refused = assertThrows(HarnessSandbox.SandboxUnavailableException.class,
                () -> HarnessSandbox.wrap(List.of("true"), link.toFile(), List.of(), HarnessSandbox.ACP_SANDBOX_KEY, true));
        assertEquals(changesTheProgram(link, target, program), refused.getMessage());
    }

    private static String isJClawsOwn(Path named, String how, Path own) {
        return "sandbox: " + named + ", the folder the coding run would work in, " + how + " " + own + ", a folder JClaw runs"
                + " from or keeps its own files in, which a confined run may not change. Give the run a folder of its own, such"
                + " as a project folder, and start it again";
    }

    /** Judged before any sandbox is looked for, so it is measured wherever the suite runs. */
    @Test
    void aFolderThatIsOrHoldsOneOfJClawsOwnIsRefusedWithNoLinkOnTheWay() throws Exception {
        System.setProperty("user.home", home.toString());
        var framework = Files.createDirectory(base.resolve("play"));
        Play.frameworkPath = framework.toFile();
        var gradle = Files.createDirectory(home.resolve(".gradle"));
        var java = Path.of(System.getProperty("java.home")).toRealPath();
        var backups = Files.createDirectories(ordinary.resolve("kept/backups"));
        DatabaseService.backupsDirForTest = backups;

        assertOwnRefused(jclaw, "is", jclaw);
        assertOwnRefused(base, "holds", jclaw);
        assertOwnRefused(framework, "is", framework);
        assertOwnRefused(gradle, "is", gradle);
        assertOwnRefused(java, "is", java);
        assertOwnRefused(jclaw.resolve("data"), "is", jclaw.resolve("data"));
        assertOwnRefused(jclaw.resolve(".git"), "is", jclaw.resolve(".git"));
        assertOwnRefused(backups, "is", backups);
        assertOwnRefused(ordinary, "holds", backups);
    }

    private static void assertOwnRefused(Path folder, String how, Path own) {
        var refused = assertThrows(HarnessSandbox.SandboxUnavailableException.class,
                () -> HarnessSandbox.wrap(List.of("true"), folder.toFile(), List.of(), HarnessSandbox.ACP_SANDBOX_KEY, true));
        assertEquals(isJClawsOwn(folder, how, own), refused.getMessage());
    }

    /** JClaw would follow whatever link the run left there to its own folder. */
    @Test
    void aFolderThatHoldsALinkOnTheWayToJClawsOwnIsRefused() throws Exception {
        var links = Files.createDirectory(base.resolve("links"));
        var link = Files.createSymbolicLink(links.resolve("jclaw"), jclaw);
        Play.applicationPath = link.toFile();

        assertOwnRefused(links, "holds", Path.of(link + " (links on the way: " + link + ")"));
    }

    /** Whoever may change a folder that the target of JClaw's link passes through chooses where the link leads. */
    @Test
    void aFolderThatALinkToJClawsOwnPassesThroughIsRefusedAndOneFurtherInIsNot() throws Exception {
        var data = Files.createDirectories(base.resolve("store/data"));
        var project = base.resolve("store/project");
        var deeper = holdingAHarness(project.resolve("src/deeper"));
        var link = jclaw.resolve("data");
        Files.delete(link);
        Files.createSymbolicLink(link, Path.of(project + "/src/../../data"));
        assertTrue(Files.isSameFile(link, data));

        var way = Path.of(link + " (links on the way: " + link + ")");
        assertOwnRefused(project.resolve("src"), "is on the way to", way);
        assertOwnRefused(project, "is on the way to", way);
        assertOwnRefused(data, "is", way);
        assertOwnRefused(data.getParent(), "holds", way);
        assumeASandbox();
        assertWorks(deeper.getParent(), "deeper", deeper);
    }

    private static String liesInJClawsProgram(Path named, Path program) {
        return liesInJClawsProgram(named, program.toString());
    }

    private static String liesInJClawsProgram(Path named, String program) {
        return "sandbox: " + named + ", the folder the coding run would work in, lies in " + program + ", a folder JClaw runs"
                + " from, which a confined run may not change. Point acp.workdir in Settings, Coding at a folder outside it, or"
                + " clear it so that the run works in its agent's own coding folder, and start the run again";
    }

    private static void assertRefusedInTheProgram(Path folder, String program) {
        var refused = assertThrows(HarnessSandbox.SandboxUnavailableException.class,
                () -> HarnessSandbox.wrap(List.of("true"), folder.toFile(), List.of(), HarnessSandbox.ACP_SANDBOX_KEY, true));
        assertEquals(liesInJClawsProgram(folder, program), refused.getMessage());
    }

    /** Judged before any sandbox is looked for, so it is measured wherever the suite runs. */
    @Test
    void aFolderInsideOneOfJClawsProgramFoldersIsRefusedUnlessItLiesInTheWorkspacesFolder() throws Exception {
        System.setProperty("user.home", home.toString());
        Play.configuration.setProperty(WORKSPACE_PATH_KEY, jclaw.resolve("workspace").toString());
        var framework = Files.createDirectories(base.resolve("play/framework")).getParent();
        Play.frameworkPath = framework.toFile();
        var java = Path.of(System.getProperty("java.home")).toRealPath();

        for (var name : List.of("bin", "bin/not-made-yet", "app/controllers", "notes", "workspace-old", "data/kept", ".git/hooks", "jre", "jre/bin")) {
            assertRefusedInTheProgram(jclaw.resolve(name), jclaw.toString());
        }
        assertRefusedInTheProgram(framework.resolve("framework"), framework.toString());
        assertRefusedInTheProgram(home.resolve(".gradle/caches"), home.resolve(".gradle").toString());
        assertRefusedInTheProgram(java.resolve("bin"), java.toString());
    }

    /** The run is refused its folder by the path it was given too: a link there leads elsewhere only for now. */
    @Test
    void aFolderWrittenInsideJClawsProgramIsRefusedUnlessItsPathGoesThroughTheWorkspacesFolder() throws Exception {
        var workspaces = jclaw.resolve("workspace");
        Play.configuration.setProperty(WORKSPACE_PATH_KEY, workspaces.toString());
        var project = Files.createDirectories(workspaces.resolve("agent/coding/project"));
        var install = Files.createSymbolicLink(base.resolve("install"), jclaw);
        for (var target : List.of(ordinary, project)) {
            var link = Files.createSymbolicLink(jclaw.resolve("bin/link-" + UUID.randomUUID()), target);
            assertRefusedInTheProgram(link, jclaw + " (links on the way: " + link + ")");
            assertRefusedInTheProgram(install.resolve("bin").resolve(link.getFileName()),
                    jclaw + " (links on the way: " + install + ", " + link + ")");
        }
        var agent = Files.createSymbolicLink(jclaw.resolve("bin/agent"), workspaces.resolve("agent"));
        assertRefusedInTheProgram(agent.resolve("coding/project"), jclaw + " (links on the way: " + agent + ")");

        assumeASandbox();
        holdingAHarness(project);
        assertWorks(Files.createSymbolicLink(jclaw.resolve("bin/workspaces"), workspaces).resolve("agent/coding"), "project", project);
        Files.delete(project.resolve("new.txt"));
        assertWorks(Files.createSymbolicLink(jclaw.resolve("bin/install"), jclaw).resolve("workspace/agent/coding"), "project", project);
    }

    /** What lies in the workspaces folder is the agents' own only where that folder holds none of JClaw's program. */
    @Test
    void aFolderOfJClawsProgramIsRefusedWhereTheWorkspacesFolderIsOrHoldsJClawsOwn() {
        for (var workspaces : List.of(jclaw, base)) {
            Play.configuration.setProperty(WORKSPACE_PATH_KEY, workspaces.toString());
            assertRefusedInTheProgram(jclaw.resolve("bin"), jclaw.toString());
        }
    }

    @Test
    void aConfinedRunWorksInAFolderOfTheWorkspacesFolderAndInAProjectBesideTheInstall() throws Exception {
        assumeASandbox();
        var workspaces = jclaw.resolve("workspace");
        Play.configuration.setProperty(WORKSPACE_PATH_KEY, workspaces.toString());
        var project = holdingAHarness(workspaces.resolve("agent/coding/project"));
        assertWorks(project.getParent(), "project", project);
        assertWorks(base, "ordinary", ordinary);

        // From there a link may lead to the operator's projects.
        Files.delete(ordinary.resolve("new.txt"));
        assertWorks(Files.createSymbolicLink(project.resolveSibling("projects"), base), "ordinary", ordinary);

        // The link may lead to JClaw's own folder too, or the operator may keep the workspaces folder itself behind one.
        Files.delete(project.resolve("new.txt"));
        var install = Files.createSymbolicLink(base.resolve("install"), jclaw);
        assertWorks(install.resolve("workspace/agent/coding"), "project", project);
        var kept = Files.move(workspaces, base.resolve("kept"));
        Files.createSymbolicLink(workspaces, kept);
        Files.delete(kept.resolve("agent/coding/project/new.txt"));
        assertWorks(project.getParent(), "project", kept.resolve("agent/coding/project"));
    }

    @Test
    void aConfinedRunInAFolderThatIsOrHoldsJClawsOwnIsRefusedLeavingNothingAndOneBesideItWorks() throws Exception {
        assumeASandbox();
        holdingAHarness(base);
        ConfigService.set(SubagentSpawnTool.ACP_WORKDIR_KEY, base.getParent().toString());
        assertRefusedMakingNothingIn(base, inFolder("base"), isJClawsOwn(base, "holds", jclaw));

        ConfigService.set(SubagentSpawnTool.ACP_WORKDIR_KEY, base.toString());
        assertRefusedMakingNothingIn(jclaw, inFolder("jclaw"), isJClawsOwn(jclaw, "is", jclaw));
        assertWorks(base, "ordinary", ordinary);
    }

    @Test
    void aRunTheSandboxLeavesAloneWorksInAFolderThatHoldsJClaw() throws Exception {
        assumeASandbox();
        ConfigService.set(HarnessSandbox.ACP_SANDBOX_KEY, "false");
        holdingAHarness(base);
        assertWorks(base.getParent(), "base", base);
    }

    @Test
    void aRunRefusedForWhereItsFolderLeadsCreatesNothing() throws Exception {
        var git = Files.createSymbolicLink(base.resolve("git"), jclaw.resolve(".git"));
        ConfigService.set(SubagentSpawnTool.ACP_WORKDIR_KEY, git.toString());
        assertRefusedMakingNothingIn(jclaw.resolve(".git"), inFolder("index.lock"),
                leadsIntoHidden(git.resolve("index.lock"), jclaw.resolve(".git")));

        var code = Files.createSymbolicLink(base.resolve("code"), jclaw.resolve("bin"));
        ConfigService.set(SubagentSpawnTool.ACP_WORKDIR_KEY, code.toString());
        var bin = jclaw.resolve("bin");
        assertRefusedMakingNothingIn(bin, inFolder("not-made-yet"),
                changesTheProgram(code.resolve("not-made-yet"), bin.resolve("not-made-yet"), jclaw));
        assertRefusedMakingNothingIn(bin, NEW_FOLDER, changesTheProgram(code.resolve("read-it"), bin.resolve("read-it"), jclaw));

        ConfigService.set(SubagentSpawnTool.ACP_WORKDIR_KEY, code.resolve("no/parent").toString());
        assertRefusedMakingNothingIn(bin, NEW_FOLDER,
                changesTheProgram(code.resolve("no/parent/read-it"), bin.resolve("no/parent/read-it"), jclaw));
    }

    /** The owner's own turn there needs no approval, and its run is still confined, since the channel is not JClaw's own. */
    @Test
    void aRunFromAnUntrustedChannelWhereOnlyUntrustedRunsAreConfinedIsRefusedBeforeItsFolderIsMade() throws Exception {
        ConfigService.set(HarnessSandbox.ACP_SANDBOX_KEY, "untrusted");
        channel = "telegram";
        var bin = jclaw.resolve("bin");
        var code = Files.createSymbolicLink(base.resolve("code"), bin);
        ConfigService.set(SubagentSpawnTool.ACP_WORKDIR_KEY, code.toString());

        assertRefusedMakingNothingIn(bin, inFolder("not-made-yet"),
                changesTheProgram(code.resolve("not-made-yet"), bin.resolve("not-made-yet"), jclaw));
    }

    @Test
    void aRunRefusedForWhereItsHarnesssStateLeadsCreatesNothingAndInBatchModeOpensNoState() throws Exception {
        assumeASandbox();
        System.setProperty("user.home", home.toString());
        ConfigService.set(SubagentSpawnTool.ACP_HARNESS_KEY, "claude");
        AcpCapabilityCatalog.setLaunchCommandForTest("claude", "");
        var state = Files.createSymbolicLink(home.resolve(".claude"), jclaw.resolve("data"));
        ConfigService.set(SubagentSpawnTool.ACP_WORKDIR_KEY, base.toString());
        var refusal = "sandbox: " + state + ", where the coding harness keeps its state, leads through a link into "
                + jclaw.resolve("data") + ", which a confined run may not read. Make it a real file or folder, and start the run"
                + " again";

        assertRefusedMakingNothingIn(base, inFolder("not-made-yet"), refusal);

        ConfigService.set(SubagentSpawnTool.ACP_MODE_KEY, "batch");
        assertWorks(base, "ordinary", ordinary);

        AcpCapabilityCatalog.setLaunchCommandForTest("claude", "/bin/sh harness.sh");
        assertRefusedMakingNothingIn(base, inFolder("not-made-yet"), refusal);
    }

    /** A Mac asked as Linux has no bwrap, so neither the run's sandbox nor the fence of one left unconfined can start. */
    @Test
    @EnabledOnOs(OS.MAC)
    void aRunRefusedBecauseBwrapCannotStartCreatesNothing() throws Exception {
        ConfigService.set(SubagentSpawnTool.ACP_WORKDIR_KEY, base.resolve("no/parent/yet").toString());
        var os = System.getProperty("os.name");
        try {
            System.setProperty("os.name", "Linux");
            var ready = HarnessSandbox.availability();
            assumeTrue(!ready.available(), "bwrap starts on this Mac");
            for (var request : List.of(inFolder("not-made-yet"), NEW_FOLDER)) {
                ConfigService.set(HarnessSandbox.ACP_SANDBOX_KEY, "true");
                var confined = assertRefusedMakingNothingIn(base, request);
                assertTrue(confined.contains("bwrap"), confined);
                // Refused at its launch, once its folder was made.
                ConfigService.set(HarnessSandbox.ACP_SANDBOX_KEY, "false");
                var fenced = assertRefusedLeavingNothing(request);
                assertTrue(fenced.contains("bwrap"), fenced);
            }
        } finally {
            System.setProperty("os.name", os);
        }
    }

    @Test
    void aRunRefusedWhereTheSystemHasNoSandboxCreatesNothing() throws Exception {
        ConfigService.set(SubagentSpawnTool.ACP_WORKDIR_KEY, base.toString());
        var os = System.getProperty("os.name");
        try {
            System.setProperty("os.name", "Windows 11");
            for (var request : List.of(inFolder("not-made-yet"), NEW_FOLDER)) {
                assertRefusedMakingNothingIn(base, request, "subagent.acp.sandbox is enabled but this platform (Windows 11) has"
                        + " no supported sandbox \u2014 native Windows needs AppContainer/Job Objects (unimplemented); on Windows"
                        + " run JClaw under WSL2. Disable the sandbox or move to a supported host.");
            }
        } finally {
            System.setProperty("os.name", os);
        }
    }

    /** What only the launch finds, once the folder is there. */
    @Test
    @EnabledOnOs(OS.MAC)
    void aRunRefusedAtItsLaunchLeavesNothingAndKeepsAFolderThatWasThere() throws Exception {
        assumeASandbox();
        ConfigService.set(SubagentSpawnTool.ACP_WORKDIR_KEY, base.toString());
        assertRefusedLeavingNothing(inFolder("a\\nb"),
                "sandbox: refusing to build a profile for a path with control characters: " + base.resolve("a\nb"));

        ConfigService.set(SubagentSpawnTool.ACP_COMMAND_KEY, "odd=name");
        var refusal = "sandbox: a command whose name holds '=' cannot be started confined: [odd=name]";
        assertRefusedLeavingNothing(inFolder("not-made-yet"), refusal);
        assertRefusedLeavingNothing(NEW_FOLDER, refusal);

        var kept = Files.createDirectory(base.resolve("empty"));
        var run = spawn("jf1545-kept", inFolder("empty"));
        assertEquals(refusal, run.get("error").getAsString());
        assertTrue(Files.isDirectory(kept), "a refused run removed a folder it had not made");
        JPA.em().clear();
        assertEquals(kept.toString(), ((SubagentRun) SubagentRun.findById(run.get("run_id").getAsLong())).workdir);
    }

    /**
     * What the check ahead of a confined Linux command leaves where it does not start the harness (JF-1491), by a stand-in
     * that ends as the check does: the run fails, on each way to start one, and its folder stays, since it was launched.
     */
    @Test
    void aRunStoppedOnceItsSandboxStartedFailsAndKeepsItsFolder() throws Exception {
        assumeASandbox();
        ConfigService.set(SubagentSpawnTool.ACP_WORKDIR_KEY, base.toString());
        // Outside the home folder, which a confined run on Linux does not see.
        var reason = Files.createTempFile(Path.of("/var/tmp"), "jf1491-", ".txt");
        try {
            Files.writeString(reason, LockedMountCheck.REFUSAL + "\n");
            var stopped = "/bin/sh -c cat${IFS}" + reason + ">&2;exit${IFS}" + LockedMountCheck.EXIT_STATUS;
            ConfigService.set(SubagentSpawnTool.ACP_COMMAND_KEY, stopped);
            var why = "ACP harness exited 126: " + LockedMountCheck.REFUSAL;
            assertEquals(why, stoppedKeepingItsFolder("json"));
            ConfigService.set(SubagentSpawnTool.ACP_MODE_KEY, "batch");
            assertEquals(why, stoppedKeepingItsFolder("batch"));

            System.setProperty("user.home", home.toString());
            ConfigService.set(SubagentSpawnTool.ACP_HARNESS_KEY, "claude");
            AcpCapabilityCatalog.setLaunchCommandForTest("claude", stopped);
            var ended = stoppedKeepingItsFolder("acp");
            // The SDK may stop reading what a harness prints as errors once that harness has ended, so it need not say why.
            assertTrue(ended.startsWith("ACP harness failed: "), ended);
        } finally {
            Files.delete(reason);
        }
    }

    /** The error of a run in {@code folder} that failed and left it there. */
    private String stoppedKeepingItsFolder(String folder) throws Exception {
        var run = spawn("jf1491-" + UUID.randomUUID(), inFolder(folder));

        assertEquals("FAILED", run.get("status").getAsString(), run.toString());
        assertTrue(Files.isDirectory(base.resolve(folder)), "its folder went");
        JPA.em().clear();
        assertEquals(base.resolve(folder).toString(),
                ((SubagentRun) SubagentRun.findById(run.get("run_id").getAsLong())).workdir);
        return run.get("error").getAsString();
    }

    /** The default: {@code subagent.acp.sandbox} is off, and no link is judged. */
    @Test
    void aRunTheSandboxLeavesAloneWorksBehindALinkIntoJClawsProgramFolders() throws Exception {
        assumeASandbox();
        ConfigService.set(HarnessSandbox.ACP_SANDBOX_KEY, "false");
        assertWorks(Files.createSymbolicLink(base.resolve("code"), jclaw), "bin", jclaw.resolve("bin"));
    }

    @Test
    void aConfinedRunWorksInAFolderBehindALinkToAnOrdinaryFolder() throws Exception {
        assumeASandbox();
        assertWorks(base, Files.createSymbolicLink(base.resolve("linked"), ordinary).getFileName().toString(), ordinary);

        // Its name only starts as JClaw's own folder's does.
        var notes = holdingAHarness(base.resolve("jclaw-notes/project"));
        assertWorks(Files.createSymbolicLink(base.resolve("notes"), notes.getParent()), "project", notes);
    }

    @Test
    void aConfinedRunMakesANewFolderBehindALinkToAnOrdinaryFolderAndWritesInIt() throws Exception {
        assumeASandbox();
        ConfigService.set(SubagentSpawnTool.ACP_WORKDIR_KEY,
                Files.createSymbolicLink(base.resolve("linked"), ordinary).toString());
        // A program of the system's: a confined run on Linux finds no script in the home folder but those in its own.
        ConfigService.set(SubagentSpawnTool.ACP_COMMAND_KEY, "/usr/bin/touch new.txt");

        for (var folder : List.of("not-made-yet", "read-it")) {
            var made = ordinary.resolve(folder);
            var run = spawn("jf1545-new-" + folder, folder.equals("read-it") ? NEW_FOLDER : inFolder(folder));

            assertEquals("COMPLETED", run.get("status").getAsString(), run.toString());
            assertTrue(Files.exists(made.resolve("new.txt")), "the run did not write in " + made);
            JPA.em().clear();
            assertEquals(made.toString(), ((SubagentRun) SubagentRun.findById(run.get("run_id").getAsLong())).workdir);
        }
    }

    @Test
    void aConfinedRunWhoseParentFolderIsJClawsOwnIsRefusedLeavingNothing() throws Exception {
        assumeASandbox();
        ConfigService.set(SubagentSpawnTool.ACP_WORKDIR_KEY, jclaw.toString());
        assertRefusedMakingNothingIn(jclaw.resolve("bin"), inFolder("bin"), liesInJClawsProgram(jclaw.resolve("bin"), jclaw));
        assertRefusedMakingNothingIn(jclaw, inFolder("not-made-yet"),
                liesInJClawsProgram(jclaw.resolve("not-made-yet"), jclaw));
        assertRefusedMakingNothingIn(jclaw, NEW_FOLDER, liesInJClawsProgram(jclaw.resolve("read-it"), jclaw));
    }

    /** By default: the agents' workspaces lie in JClaw's own folder on an ordinary install, and hold none of its program. */
    @Test
    void aConfinedRunWorksInItsAgentsCodingFolderAndBehindALinkToAnotherFolderOfTheWorkspace() throws Exception {
        assumeASandbox();
        Play.applicationPath = checkout;
        ConfigService.set(SubagentSpawnTool.ACP_WORKDIR_KEY, "");
        for (var linked : List.of(false, true)) {
            var agent = "jf1545-workspace-" + UUID.randomUUID();
            var workspace = Files.createDirectories(AgentService.workspacePath(agent));
            try {
                assertTrue(workspace.toRealPath().startsWith(checkout.toPath().toRealPath()), workspace + " is not in JClaw's folder");
                var project = holdingAHarness(workspace.resolve(linked ? "projects/fibonacci" : "coding/fibonacci"));
                if (linked) Files.createSymbolicLink(workspace.resolve("coding"), project.getParent());
                var run = spawn(agent, inFolder("fibonacci"));

                assertEquals("COMPLETED", run.get("status").getAsString(), run.toString());
                assertEquals(WORKED, run.get("reply").getAsString().strip());
                assertEquals("mine\n", Files.readString(project.resolve("new.txt")));
            } finally {
                deleteTree(workspace);
            }
        }
    }

    /** Spawns {@code request}'s run under a new agent named {@code agentName}, on its owner's turn, and returns the tool's result. */
    private JsonObject spawn(String agentName, String request) throws Exception {
        var parent = AgentService.create(agentName, "test-provider", "test-model");
        parent.enabled = true;
        parent.acpAllowed = true;
        parent.save();
        var chat = ConversationService.create(parent, channel, "u-" + agentName).id;
        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();
        var id = parent.id;
        var run = CompletableFuture.supplyAsync(() -> OwnerTagFixture.inChat(true, chat,
                        () -> new SubagentSpawnTool().execute(request, Tx.run(() -> (Agent) Agent.findById(id)))),
                work -> Thread.ofVirtual().start(work));
        try {
            return JsonParser.parseString(run.get(30, TimeUnit.SECONDS)).getAsJsonObject();
        } catch (TimeoutException e) {
            // Left going, it would write in the folders the teardown deletes. The kill commits on a thread of its own.
            CompletableFuture.runAsync(() -> SubagentRegistry.activeRunIds()
                    .forEach(runId -> SubagentRegistry.kill(runId, "the test stopped waiting for it"))).get(30, TimeUnit.SECONDS);
            run.get(30, TimeUnit.SECONDS);
            throw e;
        }
    }
}
