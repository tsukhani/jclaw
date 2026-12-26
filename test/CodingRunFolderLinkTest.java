import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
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
import services.Tx;
import tools.HarnessSandbox;
import tools.SubagentSpawnTool;
import utils.TestJvm;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * JF-1545: under {@code subagent.acp.sandbox}, where a link may lead a coding run's folder. JClaw's application folder is
 * a stand-in here, beside a folder of the operator's own, so no run writes in the checkout's {@code bin/} or {@code .git}.
 */
class CodingRunFolderLinkTest extends TransactionalUnitTest {

    private static final String WORKED = "jf1545-key\nwrote";
    private static final String NEW_FOLDER = "{\"task\":\"read it\",\"runtime\":\"acp\"}";

    private File checkout;
    private String userHome;
    /** Holds {@link #jclaw}, {@link #ordinary} and {@link #home}, under the checkout: a Linux run has a {@code /tmp} of its own. */
    private Path base;
    private Path jclaw;
    private Path ordinary;
    private Path home;

    @BeforeEach
    void setUp() throws Exception {
        Fixtures.deleteDatabase();
        EventLogger.clear();
        ConfigService.clearCache();
        llm.ProviderRegistry.refresh();
        new jobs.ToolRegistrationJob().doJob();
        ConfigService.set(HarnessSandbox.ACP_SANDBOX_KEY, "true");
        ConfigService.set(SubagentSpawnTool.ACP_COMMAND_KEY, "/bin/sh harness.sh");
        ConfigService.set(SubagentSpawnTool.ACP_HARNESS_KEY, "generic");
        ConfigService.set(SubagentSpawnTool.ACP_MODE_KEY, "json");

        checkout = Play.applicationPath;
        userHome = System.getProperty("user.home");
        base = Files.createDirectories(checkout.toPath()
                .resolve("tmp/test-coding-run-folder-link/" + TestJvm.number() + "/" + UUID.randomUUID())).toRealPath();
        jclaw = Files.createDirectory(base.resolve("jclaw"));
        ordinary = holdingAHarness(base.resolve("ordinary"));
        home = Files.createDirectory(base.resolve("home"));
        for (var name : List.of(".git", "data")) Files.createDirectory(jclaw.resolve(name));
        holdingAHarness(jclaw.resolve("bin"));
        Play.applicationPath = jclaw.toFile();
    }

    @AfterEach
    void tearDown() throws Exception {
        Play.applicationPath = checkout;
        System.setProperty("user.home", userHome);
        AcpCapabilityCatalog.clearLaunchCommandsForTest();
        for (var key : List.of(HarnessSandbox.ACP_SANDBOX_KEY, SubagentSpawnTool.ACP_WORKDIR_KEY)) ConfigService.set(key, "");
        EventLogger.clear();
        deleteTree(base);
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
        var before = allIn(base);
        var run = spawn("jf1545-" + UUID.randomUUID(), request);

        assertEquals("FAILED", run.get("status").getAsString(), run.toString());
        assertEquals(reason, run.get("error").getAsString());
        assertEquals(before, allIn(base), "the refused run left something behind");
        JPA.em().clear();
        assertNull(((SubagentRun) SubagentRun.findById(run.get("run_id").getAsLong())).workdir);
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

    /** The data volume's own name for a folder is no link, so resolving the link to it keeps that name. */
    @Test
    @EnabledOnOs(OS.MAC)
    void aConfinedRunWhoseFolderIsALinkIntoJClawsFolderUnderTheDataVolumesNameIsRefused() throws Exception {
        assumeASandbox();
        var otherName = Path.of("/System/Volumes/Data" + jclaw);
        assumeTrue(Files.exists(otherName), "this Mac has no such name for the folder");
        var code = Files.createSymbolicLink(base.resolve("code"), otherName);
        ConfigService.set(SubagentSpawnTool.ACP_WORKDIR_KEY, code.toString());

        for (var folder : List.of("bin", "not-made-yet")) {
            assertRefusedLeavingNothing(inFolder(folder),
                    changesTheProgram(code.resolve(folder), otherName.resolve(folder), jclaw));
        }
    }

    /** Judged before any sandbox is looked for, so it is measured wherever the suite runs. */
    @Test
    void aFolderThatIsALinkToAnyFolderJClawRunsFromIsRefused() throws Exception {
        System.setProperty("user.home", home.toString());
        var framework = Play.frameworkPath.toPath().toRealPath();
        var gradle = Files.createDirectories(home.resolve(".gradle/caches")).getParent();
        assertLinkRefused(jclaw, jclaw);
        assertLinkRefused(jclaw.resolve("bin"), jclaw);
        assertLinkRefused(base, jclaw);
        assertLinkRefused(framework, framework);
        assertLinkRefused(framework.resolve("framework"), framework);
        assertLinkRefused(gradle.resolve("caches"), gradle);
        assertLinkRefused(home, gradle);
    }

    private void assertLinkRefused(Path target, Path program) throws Exception {
        var link = Files.createSymbolicLink(base.resolve("link-" + UUID.randomUUID()), target);
        var refused = assertThrows(HarnessSandbox.SandboxUnavailableException.class,
                () -> HarnessSandbox.wrap(List.of("true"), link.toFile(), List.of(), HarnessSandbox.ACP_SANDBOX_KEY, true));
        assertEquals(changesTheProgram(link, target, program), refused.getMessage());
    }

    @Test
    void aRunRefusedForWhereItsFolderLeadsCreatesNothing() throws Exception {
        var git = Files.createSymbolicLink(base.resolve("git"), jclaw.resolve(".git"));
        ConfigService.set(SubagentSpawnTool.ACP_WORKDIR_KEY, git.toString());
        assertRefusedLeavingNothing(inFolder("index.lock"), leadsIntoHidden(git.resolve("index.lock"), jclaw.resolve(".git")));

        var code = Files.createSymbolicLink(base.resolve("code"), jclaw.resolve("bin"));
        ConfigService.set(SubagentSpawnTool.ACP_WORKDIR_KEY, code.toString());
        assertRefusedLeavingNothing(inFolder("not-made-yet"),
                changesTheProgram(code.resolve("not-made-yet"), jclaw.resolve("bin/not-made-yet"), jclaw));
        assertRefusedLeavingNothing(NEW_FOLDER, changesTheProgram(code.resolve("read-it"), jclaw.resolve("bin/read-it"), jclaw));

        ConfigService.set(SubagentSpawnTool.ACP_WORKDIR_KEY, code.resolve("no/parent").toString());
        assertRefusedLeavingNothing(NEW_FOLDER,
                changesTheProgram(code.resolve("no/parent/read-it"), jclaw.resolve("bin/no/parent/read-it"), jclaw));
    }

    @Test
    void aRunRefusedForWhereItsHarnesssStateLeadsCreatesNothingAndInBatchModeOpensNoState() throws Exception {
        assumeASandbox();
        System.setProperty("user.home", home.toString());
        ConfigService.set(SubagentSpawnTool.ACP_HARNESS_KEY, "claude");
        AcpCapabilityCatalog.setLaunchCommandForTest("claude", "");
        var state = Files.createSymbolicLink(home.resolve(".claude"), jclaw.resolve("data"));
        ConfigService.set(SubagentSpawnTool.ACP_WORKDIR_KEY, base.toString());

        assertRefusedLeavingNothing(inFolder("not-made-yet"), "sandbox: " + state + ", where the coding harness keeps its state,"
                + " leads through a link into " + jclaw.resolve("data")
                + ", which a confined run may not read. Make it a real file or folder, and start the run again");

        ConfigService.set(SubagentSpawnTool.ACP_MODE_KEY, "batch");
        assertWorks(base, "ordinary", ordinary);
    }

    /** A Mac asked as Linux has no bwrap, so the run's sandbox cannot start. */
    @Test
    @EnabledOnOs(OS.MAC)
    void aRunRefusedBecauseBwrapCannotStartCreatesNothing() throws Exception {
        ConfigService.set(SubagentSpawnTool.ACP_WORKDIR_KEY, base.toString());
        var os = System.getProperty("os.name");
        try {
            System.setProperty("os.name", "Linux");
            var ready = HarnessSandbox.availability();
            assumeTrue(!ready.available(), "bwrap starts on this Mac");
            var before = allIn(base);
            var run = spawn("jf1545-bwrap", inFolder("not-made-yet"));

            assertEquals("FAILED", run.get("status").getAsString(), run.toString());
            assertTrue(run.get("error").getAsString().startsWith("subagent.acp.sandbox is enabled but 'bwrap' is not available ("),
                    run.toString());
            assertEquals(before, allIn(base), "the refused run left something behind");
        } finally {
            System.setProperty("os.name", os);
        }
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
    void aConfinedRunMakesANewFolderBehindALinkToAnOrdinaryFolder() throws Exception {
        assumeASandbox();
        ConfigService.set(SubagentSpawnTool.ACP_WORKDIR_KEY,
                Files.createSymbolicLink(base.resolve("linked"), ordinary).toString());
        ConfigService.set(SubagentSpawnTool.ACP_COMMAND_KEY, "/bin/pwd -P");

        var run = spawn("jf1545-new", inFolder("not-made-yet"));

        assertEquals("COMPLETED", run.get("status").getAsString(), run.toString());
        assertEquals(ordinary.resolve("not-made-yet").toString(), run.get("reply").getAsString().strip());
    }

    @Test
    void aConfinedRunWorksInAFolderWrittenInsideJClawsOwn() throws Exception {
        assumeASandbox();
        assertWorks(jclaw, "bin", jclaw.resolve("bin"));
    }

    /** The agents' workspaces lie in JClaw's own folder on an ordinary install, and hold none of its program. */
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

    /** Spawns {@code request}'s run under a new agent named {@code agentName} and returns the tool's result. */
    private static JsonObject spawn(String agentName, String request) throws Exception {
        var parent = AgentService.create(agentName, "test-provider", "test-model");
        parent.enabled = true;
        parent.acpAllowed = true;
        parent.save();
        ConversationService.create(parent, "web", "u-" + agentName);
        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();
        var id = parent.id;
        var result = CompletableFuture.supplyAsync(() -> new SubagentSpawnTool().execute(request, Tx.run(() -> (Agent) Agent.findById(id))),
                work -> Thread.ofVirtual().start(work)).get(30, TimeUnit.SECONDS);
        return JsonParser.parseString(result).getAsJsonObject();
    }
}
