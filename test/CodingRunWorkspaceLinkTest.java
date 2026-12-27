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
import services.AgentService;
import services.ConfigService;
import services.ConversationService;
import services.EventLogger;
import services.KeptSkillFiles;
import services.Tx;
import services.WorkspaceFiles;
import tools.GenericAdapter;
import tools.HarnessSandbox;
import tools.SubagentSpawnTool;
import utils.TestJvm;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * JF-1567: under {@code subagent.acp.sandbox}, a coding run whose folder a link leads to one of the agents' workspaces. The
 * workspaces lie in a stand-in for JClaw's folder, as on an install, with ordinary folders beside it.
 */
class CodingRunWorkspaceLinkTest extends TransactionalUnitTest {

    private static final String WORKSPACE_PATH_KEY = "jclaw.workspace.path";
    private static final String OWN = "jf1567-own";
    private static final String OTHER = "jf1567-other";
    private static final String WORKED = "jf1567-key\nwrote";
    private static final String NEW_FOLDER = "{\"task\":\"read it\",\"runtime\":\"acp\"}";
    /** What the system says to a rename of the folder a run works in. On Linux, the second where that lies in the home folder. */
    private static final List<String> STAYS = OS.MAC.isCurrentOs() ? List.of("Operation not permitted")
            : List.of("Read-only file system", "Device or resource busy");
    private static final FileTime LONG_AGO = FileTime.from(Instant.parse("2001-02-03T04:05:06Z"));

    private File checkout;
    private String savedRoot;
    /** Holds {@link #jclaw} and the ordinary folders, under the checkout: a Linux run has a {@code /tmp} of its own. */
    private Path base;
    private Path jclaw;
    private Path workspaces;

    @BeforeEach
    void setUp() throws Exception {
        Fixtures.deleteDatabase();
        EventLogger.clear();
        ConfigService.clearCache();
        ProviderRegistry.refresh();
        new ToolRegistrationJob().doJob();
        checkout = Play.applicationPath;
        savedRoot = Play.configuration.getProperty(WORKSPACE_PATH_KEY);
        base = Files.createDirectories(checkout.toPath()
                .resolve("tmp/test-coding-run-workspace-link/" + TestJvm.number() + "-" + UUID.randomUUID())).toRealPath();
        jclaw = Files.createDirectory(base.resolve("jclaw"));
        workspaces = Files.createDirectory(jclaw.resolve("workspace"));
        Play.applicationPath = jclaw.toFile();
        Play.configuration.setProperty(WORKSPACE_PATH_KEY, workspaces.toString());

        ConfigService.set(HarnessSandbox.ACP_SANDBOX_KEY, "true");
        ConfigService.set(SubagentSpawnTool.ACP_COMMAND_KEY, "/bin/sh harness.sh");
        ConfigService.set(SubagentSpawnTool.ACP_HARNESS_KEY, "generic");
        ConfigService.set(SubagentSpawnTool.ACP_MODE_KEY, "json");
        for (var name : List.of(Agent.MAIN_AGENT_NAME, OWN, OTHER)) agent(name);
    }

    @AfterEach
    void tearDown() throws Exception {
        Play.applicationPath = checkout;
        Play.configuration.setProperty(WORKSPACE_PATH_KEY, savedRoot);
        for (var key : List.of(HarnessSandbox.ACP_SANDBOX_KEY, SubagentSpawnTool.ACP_WORKDIR_KEY)) ConfigService.set(key, "");
        EventLogger.clear();
        deleteTree(base);
    }

    private static Agent agent(String name) {
        var agent = AgentService.create(name, "test-provider", "test-model");
        agent.enabled = true;
        agent.acpAllowed = true;
        agent.save();
        return agent;
    }

    private static void deleteTree(Path root) throws IOException {
        if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) return;
        try (var walk = Files.walk(root)) {
            for (var p : walk.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
        }
    }

    /** {@code folder}, made with the stand-in harness every run starts in its own folder and the file it reads. */
    private static Path holdingAHarness(Path folder) throws IOException {
        Files.createDirectories(folder);
        Files.writeString(folder.resolve("harness.sh"),
                "cat > /dev/null\necho \"$(cat key.txt)\"\n{ echo mine > new.txt; } 2>/dev/null && echo wrote\n");
        Files.writeString(folder.resolve("key.txt"), "jf1567-key\n");
        return folder;
    }

    private static String inFolder(String name) {
        return "{\"task\":\"read it\",\"runtime\":\"acp\",\"folder\":\"" + name + "\"}";
    }

    private Path workspaceOf(String agent) {
        return workspaces.resolve(agent);
    }

    /** Puts a link to {@code target} at {@code at}, in place of what is there. */
    private static Path link(Path at, Path target) throws IOException {
        deleteTree(at);
        return Files.createSymbolicLink(at, target);
    }

    private Path linkCodingFolderOf(String agent, Path target) throws IOException {
        return link(workspaceOf(agent).resolve("coding"), target);
    }

    /** Everything in {@link #base} with its time, once each is old: what is made and removed again leaves a new one above. */
    private Map<Path, FileTime> agedFiles() throws IOException {
        try (var walk = Files.walk(base)) {
            for (var p : walk.filter(p -> !Files.isSymbolicLink(p)).toList()) Files.setLastModifiedTime(p, LONG_AGO);
        }
        return files();
    }

    private Map<Path, FileTime> files() throws IOException {
        var out = new TreeMap<Path, FileTime>();
        try (var walk = Files.walk(base)) {
            for (var p : walk.toList()) out.put(p, Files.getLastModifiedTime(p, LinkOption.NOFOLLOW_LINKS));
        }
        return out;
    }

    private static String leads(Path named, String where) {
        return "sandbox: " + named + ", the folder the coding run would work in, leads through a link " + where
                + ". Replace the link with a real folder, and start the run again";
    }

    private static String into(Path named, Path workspace, String agent) {
        return leads(named, "into " + workspace + ", the workspace of the agent " + agent);
    }

    private static String holding(Path named, Path folder, Path workspace) {
        return leads(named, "to " + folder + ", which holds " + workspace + ", the workspace of the agent " + OTHER);
    }

    private static String replacing(Path named, Path folder, Path workspace) {
        return leads(named, "to " + folder + ", where " + workspace + ", the workspace of the agent " + OTHER
                + ", could be replaced");
    }

    /** {@code agent}'s run ends refused with {@code reason}, having made and changed nothing and recorded no folder. */
    private void assertRefused(String agent, String request, String reason) throws Exception {
        var before = agedFiles();
        var run = spawn(agent, request);

        assertEquals("FAILED", run.get("status").getAsString(), run.toString());
        assertEquals(reason, run.get("error").getAsString());
        assertEquals(before, files(), "the refused run left something behind: " + run);
        JPA.em().clear();
        assertNull(((SubagentRun) SubagentRun.findById(run.get("run_id").getAsLong())).workdir);
    }

    private void assertWorks(String agent, String folder, Path worksIn) throws Exception {
        var run = spawn(agent, inFolder(folder));

        assertEquals("COMPLETED", run.get("status").getAsString(), run.toString());
        assertEquals(WORKED, run.get("reply").getAsString().strip());
        assertEquals("mine\n", Files.readString(worksIn.resolve("new.txt")));
        Files.delete(worksIn.resolve("new.txt"));
    }

    private static void assumeASandbox() {
        var ready = HarnessSandbox.availability();
        assumeTrue(ready.available(), "no working sandbox here: " + ready.reason());
    }

    /** Spawns {@code request}'s run under the agent {@code name}, as its copy, and returns the tool's result. */
    private static JsonObject spawn(String name, String request) throws Exception {
        var parent = Agent.findByName(name);
        ConversationService.create(parent, "web", "u-" + UUID.randomUUID());
        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();
        var id = parent.id;
        var result = CompletableFuture.supplyAsync(() -> new SubagentSpawnTool().execute(request, Tx.run(() -> (Agent) Agent.findById(id))),
                work -> Thread.ofVirtual().start(work)).get(30, TimeUnit.SECONDS);
        return JsonParser.parseString(result).getAsJsonObject();
    }

    @Test
    void aConfinedRunWhoseCodingFolderIsALinkIntoAnotherAgentsWorkspaceIsRefusedAndMakesNothing() throws Exception {
        assumeASandbox();
        for (var owner : List.of(Agent.MAIN_AGENT_NAME, OTHER)) {
            var theirs = workspaceOf(owner);
            for (var behind : List.of(theirs, Files.createDirectories(theirs.resolve("notes/private")))) {
                holdingAHarness(behind.resolve("project"));
                var coding = linkCodingFolderOf(OWN, behind);
                assertRefused(OWN, inFolder("project"), into(coding.resolve("project"), theirs, owner));
                assertRefused(OWN, inFolder("not-made-yet"), into(coding.resolve("not-made-yet"), theirs, owner));
                assertRefused(OWN, NEW_FOLDER, into(coding.resolve("read-it"), theirs, owner));
            }
        }
    }

    @Test
    void theMainAgentsConfinedRunIsHeldToItToo() throws Exception {
        assumeASandbox();
        var theirs = workspaceOf(OTHER);
        holdingAHarness(theirs.resolve("project"));
        var coding = linkCodingFolderOf(Agent.MAIN_AGENT_NAME, theirs);
        assertRefused(Agent.MAIN_AGENT_NAME, inFolder("project"), into(coding.resolve("project"), theirs, OTHER));
        assertRefused(Agent.MAIN_AGENT_NAME, NEW_FOLDER, into(coding.resolve("read-it"), theirs, OTHER));
    }

    /** A folder made there would be the workspace of a new agent of its name, with all the run left in it. */
    @Test
    void aConfinedRunWhoseCodingFolderIsALinkToTheFolderOfAllWorkspacesIsRefusedAndMakesNothing() throws Exception {
        assumeASandbox();
        holdingAHarness(workspaces.resolve("shared"));
        for (var name : List.of(OWN, Agent.MAIN_AGENT_NAME)) {
            var coding = linkCodingFolderOf(name, workspaces);
            for (var folder : List.of("shared", "read-it")) {
                assertRefused(name, folder.equals("shared") ? inFolder(folder) : NEW_FOLDER, leads(coding.resolve(folder),
                        "to " + workspaces.resolve(folder) + ", which lies beside the agents' workspaces in " + workspaces));
            }
            assertRefused(name, inFolder(OTHER), into(coding.resolve(OTHER), workspaceOf(OTHER), OTHER));

            holdingAHarness(workspaces);
            coding = linkCodingFolderOf(name, jclaw);
            assertRefused(name, inFolder("workspace"), leads(coding.resolve("workspace"),
                    "to " + workspaces + ", which holds the agents' workspaces"));
        }
    }

    /** The workspaces lie outside JClaw's own folder here, or a folder that holds them would be refused as one that holds that. */
    @Test
    void aConfinedRunWhoseFolderIsALinkToOneThatHoldsTheFolderOfAllWorkspacesIsRefusedAndMakesNothing() throws Exception {
        assumeASandbox();
        var holder = holdingAHarness(base.resolve("agents"));
        workspaces = Files.move(workspaces, holder.resolve("workspace"));
        Play.configuration.setProperty(WORKSPACE_PATH_KEY, workspaces.toString());
        for (var name : List.of(OWN, Agent.MAIN_AGENT_NAME)) {
            var coding = linkCodingFolderOf(name, base);
            assertRefused(name, inFolder("agents"), leads(coding.resolve("agents"),
                    "to " + holder + ", which holds the agents' workspaces"));
        }
    }

    @Test
    void aConfinedRunWhoseFolderIsALinkToItsAgentsWholeWorkspaceIsRefusedAndMakesNothing() throws Exception {
        assumeASandbox();
        for (var name : List.of(OWN, Agent.MAIN_AGENT_NAME)) {
            var workspace = holdingAHarness(workspaceOf(name));
            for (var up : List.of(workspaces, Path.of(".."))) {
                var coding = linkCodingFolderOf(name, up);
                assertRefused(name, inFolder(name), leads(coding.resolve(name), "to " + workspace + ", the agent's own workspace"));
            }
        }
    }

    /** The agent's workspace is a link itself here, so a run beside where it leads could put another folder there. */
    @Test
    void aConfinedRunIsRefusedALinkToAFolderWhereItCouldReplaceItsAgentsWorkspace() throws Exception {
        assumeASandbox();
        for (var name : List.of(OWN, Agent.MAIN_AGENT_NAME)) {
            var files = workspaces.resolve("files-of-" + name);
            var really = holdingAHarness(files.resolve("group/deeper/home"));
            var way = holdingAHarness(files.resolve("way"));
            holdingAHarness(files.resolve("group"));
            link(way.resolve("current"), really);
            link(workspaceOf(name), way.resolve("current"));

            var coding = workspaceOf(name).resolve("coding");
            linkCodingFolderOf(name, files);
            for (var folder : List.of("group", "way")) {
                assertRefused(name, inFolder(folder), leads(coding.resolve(folder), "to " + files.resolve(folder)
                        + ", where the run could replace " + really + ", the agent's own workspace"));
            }
            assertWorks(name, "beside", holdingAHarness(files.resolve("beside")));
            linkCodingFolderOf(name, really.getParent());
            assertRefused(name, inFolder("home"), leads(coding.resolve("home"), "to " + really + ", the agent's own workspace"));
        }
    }

    /** No link leads the run there: {@code acp.workdir} names the folder of all workspaces, and the run one of them. */
    @Test
    void aConfinedRunInAWholeWorkspaceChangesWhatItHoldsAndCannotPutALinkInItsPlace() throws Exception {
        assumeASandbox();
        ConfigService.set(SubagentSpawnTool.ACP_WORKDIR_KEY, workspaces.toString());
        // A folder the run may write in on macOS. On Linux its temp folder is another file system, which no rename reaches.
        var temp = Files.createTempDirectory("jf1567").toRealPath();
        try {
            for (var name : List.of(OWN, Agent.MAIN_AGENT_NAME)) {
                var workspace = workspaceOf(name);
                Files.writeString(workspace.resolve("harness.sh"), """
                        cat > /dev/null
                        mkdir -p "$PWD/made/deeper" && mv made/deeper moved && rmdir made && echo free inside
                        cd /
                        /usr/bin/perl -e 'print rename($ARGV[0], $ARGV[1]) && symlink($ARGV[2], $ARGV[0]) ? "replaced" : $!' \
                            '%s' '%s/aside' '%s'
                        """.formatted(workspace, OS.MAC.isCurrentOs() ? temp : workspaces, workspaceOf(OTHER)));
                var run = spawn(name, inFolder(name));

                assertEquals("COMPLETED", run.get("status").getAsString(), run.toString());
                var reply = run.get("reply").getAsString().strip();
                assertTrue(STAYS.stream().map("free inside\n"::concat).anyMatch(reply::equals), reply);
                assertTrue(Files.isDirectory(workspace, LinkOption.NOFOLLOW_LINKS));
                assertTrue(Files.isDirectory(workspace.resolve("moved")));
            }
        } finally {
            deleteTree(temp);
        }
    }

    @Test
    void aConfinedRunWhoseFolderIsALinkToOneThatHoldsAnotherAgentsWorkspaceIsRefused() throws Exception {
        assumeASandbox();
        var projects = holdingAHarness(workspaces.resolve("files/projects"));
        var theirs = Files.createDirectory(projects.resolve("theirs"));
        link(workspaceOf(OTHER), theirs);
        var coding = linkCodingFolderOf(OWN, projects.getParent());
        assertRefused(OWN, inFolder("projects"), leads(coding.resolve("projects"),
                "to " + projects + ", which holds " + theirs + ", the workspace of the agent " + OTHER));
    }

    /** The other agent's workspace is a link to a second link here, which a run beside that one could lead elsewhere. */
    @Test
    void aConfinedRunIsRefusedALinkToAFolderWhereItCouldReplaceAnotherAgentsWorkspace() throws Exception {
        assumeASandbox();
        var theirs = Files.createDirectories(workspaces.resolve("homes/theirs"));
        for (var name : List.of(OWN, Agent.MAIN_AGENT_NAME)) {
            for (var files : List.of(workspaces.resolve("files"), base.resolve("files"))) {
                holdingAHarness(files);
                var way = holdingAHarness(files.resolve("way"));
                Files.writeString(way.resolve("harness.sh"),
                        "cat > /dev/null\nrm current && ln -s '%s' current && echo replaced\n".formatted(workspaceOf(name)));
                link(way.resolve("current"), theirs);
                link(workspaceOf(OTHER), way.resolve("current"));

                var coding = linkCodingFolderOf(name, files);
                assertRefused(name, inFolder("way"), replacing(coding.resolve("way"), way, theirs));
                linkCodingFolderOf(name, files.getParent());
                assertRefused(name, inFolder("files"), replacing(coding.resolve("files"), files, theirs));
                assertEquals(theirs, workspaceOf(OTHER).toRealPath());

                linkCodingFolderOf(name, files);
                assertWorks(name, "beside", holdingAHarness(files.resolve("beside")));
                linkCodingFolderOf(name, way);
                assertWorks(name, "project", holdingAHarness(way.resolve("project")));
            }
        }
    }

    /** The other agent's link goes into a folder and leaves it again by "..", which a link in its place leads elsewhere. */
    @Test
    void aConfinedRunIsRefusedAFolderThatAnotherAgentsLinkPassesThrough() throws Exception {
        assumeASandbox();
        var theirs = Files.createDirectories(workspaces.resolve("homes/theirs"));
        var files = workspaces.resolve("files");
        var passed = holdingAHarness(files.resolve("group/passed"));
        var group = holdingAHarness(passed.getParent());
        link(workspaceOf(OTHER), passed.resolve("../../../homes/theirs"));
        assertEquals(theirs, workspaceOf(OTHER).toRealPath());
        for (var name : List.of(OWN, Agent.MAIN_AGENT_NAME)) {
            var coding = linkCodingFolderOf(name, files);
            assertRefused(name, inFolder("group"), replacing(coding.resolve("group"), group, theirs));
            assertWorks(name, "beside", holdingAHarness(files.resolve("beside")));
            linkCodingFolderOf(name, group);
            assertWorks(name, "project", holdingAHarness(group.resolve("project")));
        }
    }

    /** A run that made the folder would make the other agent's workspace, with what it left there. */
    @Test
    void aConfinedRunIsRefusedAFolderOnTheWayToWhereAnotherAgentsWorkspaceIsNotMadeYet() throws Exception {
        assumeASandbox();
        for (var name : List.of(OWN, Agent.MAIN_AGENT_NAME)) {
            var files = workspaces.resolve("files-for-" + name);
            var group = holdingAHarness(files.resolve("group"));
            var theirs = group.resolve("deeper/theirs");
            link(workspaceOf(OTHER), theirs);

            var coding = linkCodingFolderOf(name, files);
            assertRefused(name, inFolder("group"), holding(coding.resolve("group"), group, theirs));
            deleteTree(group);
            assertRefused(name, inFolder("group"), holding(coding.resolve("group"), group, theirs));
            linkCodingFolderOf(name, Files.createDirectory(group));
            assertRefused(name, inFolder("deeper"), holding(coding.resolve("deeper"), theirs.getParent(), theirs));
            linkCodingFolderOf(name, Files.createDirectory(theirs.getParent()));
            assertRefused(name, inFolder("theirs"), into(coding.resolve("theirs"), theirs, OTHER));
            assertWorks(name, "beside", holdingAHarness(theirs.resolveSibling("beside")));

            link(workspaceOf(OTHER), files.resolve("read-it"));
            linkCodingFolderOf(name, files);
            assertRefused(name, NEW_FOLDER, into(coding.resolve("read-it"), files.resolve("read-it"), OTHER));

            var way = holdingAHarness(base.resolve("way"));
            link(way.resolve("current"), theirs);
            link(workspaceOf(OTHER), way.resolve("current"));
            linkCodingFolderOf(name, base);
            assertRefused(name, inFolder("way"), replacing(coding.resolve("way"), way, theirs));
            assertEquals(way.resolve("current"), Files.readSymbolicLink(workspaceOf(OTHER)));
            assertEquals(theirs, Files.readSymbolicLink(way.resolve("current")));
            assertFalse(Files.exists(theirs, LinkOption.NOFOLLOW_LINKS));
        }
    }

    /** Such a link gives its agent no workspace (JF-1569), so no folder on the way is one of another agent's. */
    @Test
    void aConfinedRunWorksOnTheWayOfALinkThatLeadsToNoWorkspace() throws Exception {
        assumeASandbox();
        var way = holdingAHarness(workspaces.resolve("files/way"));
        link(workspaceOf(OTHER), way.resolve("current"));
        for (var name : List.of(OWN, Agent.MAIN_AGENT_NAME)) {
            linkCodingFolderOf(name, way.getParent());
            for (var end : List.of(Files.createDirectories(base.resolve("outside")), base.resolve("missing"), workspaces)) {
                link(way.resolve("current"), end);
                assertWorks(name, "way", way);
            }
        }
    }

    @Test
    void anotherAgentsBrokenLinkStopsNoConfinedRunButOneThatCouldMendIt() throws Exception {
        assumeASandbox();
        var files = workspaces.resolve("files");
        var round = holdingAHarness(files.resolve("round"));
        link(round.resolve("a"), Path.of("b"));
        link(round.resolve("b"), Path.of("a"));
        for (var name : List.of(OWN, Agent.MAIN_AGENT_NAME)) {
            var coding = linkCodingFolderOf(name, files);
            var beside = holdingAHarness(files.resolve("beside"));
            for (var nowhere : List.of(Path.of("."), Path.of("missing"), Path.of(OTHER), base, base.resolve("missing"),
                    files.resolve("missing"), round.resolve("a"))) {
                link(workspaceOf(OTHER), nowhere);
                assertWorks(name, "beside", beside);
            }
            assertRefused(name, inFolder("round"), holding(coding.resolve("round"), round, round.resolve("b")));
        }
    }

    /** JClaw asks before it makes the folder and again as it starts the run, by when something may have put a link there. */
    @Test
    void aLinkPutInTheFoldersPlaceOnceItWasJudgedIsRefusedAsTheRunStarts() throws Exception {
        assumeASandbox();
        var folder = holdingAHarness(workspaceOf(OWN).resolve("coding/project"));
        var theirs = workspaceOf(OTHER);
        for (var own : Arrays.asList(WorkspaceFiles.workspacePathAsNamed(OWN), null)) {
            var run = new HarnessSandbox.RunFolder(folder.toFile(), folder, own);
            HarnessSandbox.refuseBeforeFolderIsMade(run, List.of());
            HarnessSandbox.wrapCodingRun(List.of("true"), run, new GenericAdapter(), false);

            link(folder, theirs);
            var refused = assertThrows(HarnessSandbox.SandboxUnavailableException.class,
                    () -> HarnessSandbox.wrapCodingRun(List.of("true"), run, new GenericAdapter(), false));
            assertEquals(into(folder, theirs, OTHER), refused.getMessage());
            deleteTree(folder);
            holdingAHarness(folder);
        }
    }

    /** Then no workspace is the run's own. */
    @Test
    void aRunOfNoAgentIsRefusedALinkIntoAnyWorkspace() throws Exception {
        for (var name : List.of(Agent.MAIN_AGENT_NAME, OWN)) {
            var link = link(base.resolve("link"), workspaceOf(name));
            var run = new HarnessSandbox.RunFolder(link.toFile(), link, null);
            var refused = assertThrows(HarnessSandbox.SandboxUnavailableException.class,
                    () -> HarnessSandbox.refuseBeforeFolderIsMade(run, List.of()));
            assertEquals(into(link, workspaceOf(name), name), refused.getMessage());
        }
    }

    /** macOS opens a name in another letter case, and shows the volume of the home folders at a second path. */
    @Test
    @EnabledOnOs(OS.MAC)
    void aConfinedRunIsRefusedAnotherAgentsWorkspaceByEveryNameMacOsHasForIt() throws Exception {
        assumeASandbox();
        assumeTrue(Files.exists(base.resolve("JCLAW")), "this volume tells letter cases apart");
        var theirs = workspaceOf(OTHER);
        for (var name : List.of(workspaceOf(OTHER.toUpperCase(Locale.ROOT)), Path.of("/System/Volumes/Data" + theirs))) {
            var coding = linkCodingFolderOf(OWN, name);
            assertRefused(OWN, NEW_FOLDER, into(coding.resolve("read-it"), theirs, OTHER));
        }

        deleteTree(theirs);
        var coding = linkCodingFolderOf(OWN, workspaces);
        assertRefused(OWN, inFolder(OTHER.toUpperCase(Locale.ROOT)),
                into(coding.resolve(OTHER.toUpperCase(Locale.ROOT)), theirs, OTHER));
    }

    /** The links on the way, and a folder there that is not made yet, may be spelled by any of those names as well. */
    @Test
    @EnabledOnOs(OS.MAC)
    void aConfinedRunIsRefusedTheWayToAnotherAgentsWorkspaceByEveryNameMacOsHasForIt() throws Exception {
        assumeASandbox();
        assumeTrue(Files.exists(base.resolve("JCLAW")), "this volume tells letter cases apart");
        var volume = "/System/Volumes/Data";
        var files = workspaces.resolve("files");
        var way = holdingAHarness(files.resolve("way"));
        var made = Files.createDirectories(workspaces.resolve("homes/theirs"));
        var coding = linkCodingFolderOf(OWN, files);
        for (var theirs : List.of(made, files.resolve("group/theirs"))) {
            for (var spelled : List.of(Path.of(volume + theirs), workspaces.resolveSibling("WORKSPACE")
                    .resolve(workspaces.relativize(theirs)))) {
                link(way.resolve("current"), spelled);
                link(workspaceOf(OTHER), Path.of(volume + files + "/WAY/CURRENT"));
                assertRefused(OWN, inFolder("WAY"), replacing(coding.resolve("WAY"), way, theirs));
            }
        }
        for (var spelled : List.of("group", "GROUP")) {
            assertRefused(OWN, inFolder(spelled), holding(coding.resolve(spelled), files.resolve(spelled),
                    files.resolve("group/theirs")));
        }
    }

    /** Of a hidden folder that is not there yet, only its name can tell. */
    @Test
    @EnabledOnOs(OS.MAC)
    void aConfinedRunIsRefusedAHiddenFolderNotThereYetInAnotherSpellingOfItsName() throws Exception {
        assumeASandbox();
        assumeTrue(Files.exists(base.resolve("JCLAW")), "this volume tells letter cases apart");
        var savedKept = Play.configuration.getProperty(KeptSkillFiles.ROOT_PROPERTY);
        try {
            var kept = base.resolve("kept");
            Play.configuration.setProperty(KeptSkillFiles.ROOT_PROPERTY, kept.toString());
            var coding = linkCodingFolderOf(OWN, base);
            for (var spelled : List.of("kept", "KEPT")) {
                assertRefused(OWN, inFolder(spelled), leads(coding.resolve(spelled),
                        "into " + kept + ", which a confined run may not read"));
            }
        } finally {
            if (savedKept == null) Play.configuration.remove(KeptSkillFiles.ROOT_PROPERTY);
            else Play.configuration.setProperty(KeptSkillFiles.ROOT_PROPERTY, savedKept);
        }
    }

    /** Each run here is a subagent's, which works in the workspace its parent shares with it. */
    @Test
    void aConfinedRunWorksInItsAgentsWorkspaceWithAndWithoutALinkInIt() throws Exception {
        assumeASandbox();
        for (var name : List.of(OWN, Agent.MAIN_AGENT_NAME)) {
            var coding = workspaceOf(name).resolve("coding");
            assertWorks(name, "project", holdingAHarness(coding.resolve("project")));

            var projects = workspaceOf(name).resolve("projects");
            holdingAHarness(projects.resolve("project"));
            linkCodingFolderOf(name, projects);
            assertWorks(name, "project", projects.resolve("project"));
        }
    }

    @Test
    void aConfinedRunOfAnAgentWhoseWorkspaceIsALinkIsJudgedByWhereThatLeads() throws Exception {
        assumeASandbox();
        var theirs = workspaceOf(OTHER);
        holdingAHarness(theirs.resolve("coding/project"));
        var own = link(workspaceOf(OWN), theirs);
        assertRefused(OWN, inFolder("project"), into(own.resolve("coding/project"), theirs, OTHER));
        assertRefused(OWN, NEW_FOLDER, into(own.resolve("coding/read-it"), theirs, OTHER));

        var ordinary = holdingAHarness(workspaces.resolve("jf1567-files/coding/project"));
        link(own, workspaces.resolve("jf1567-files"));
        assertWorks(OWN, "project", ordinary);
    }

    /** The agent whose workspace is that link is the one refused there. */
    @Test
    void aFolderOfTheAgentsOwnThatAnotherAgentsWorkspaceIsALinkToStaysItsOwn() throws Exception {
        assumeASandbox();
        var projects = workspaceOf(OWN).resolve("projects");
        holdingAHarness(projects.resolve("project"));
        link(workspaceOf(OTHER), projects);
        linkCodingFolderOf(OWN, projects);
        assertWorks(OWN, "project", projects.resolve("project"));
    }

    /** The agent's row and its folder may spell its name in two letter cases, which macOS opens as one. */
    @Test
    @EnabledOnOs(OS.MAC)
    void aFolderOfTheAgentsOwnStaysItsOwnWhereItsWorkspaceIsSpelledInAnotherLetterCase() throws Exception {
        assumeASandbox();
        assumeTrue(Files.exists(base.resolve("JCLAW")), "this volume tells letter cases apart");
        deleteTree(workspaceOf(OWN));
        var spelled = Files.createDirectory(workspaces.resolve(OWN.toUpperCase(Locale.ROOT)));
        var projects = holdingAHarness(spelled.resolve("projects/project")).getParent();
        link(workspaceOf(OTHER), projects);
        linkCodingFolderOf(OWN, projects);
        assertEquals(spelled, workspaceOf(OWN).toRealPath());
        assertWorks(OWN, "project", projects.resolve("project"));
    }

    @Test
    void aConfinedRunWorksBehindALinkToAnOrdinaryFolderInTheWorkspacesFolderAndOutsideIt() throws Exception {
        assumeASandbox();
        for (var ordinary : List.of(base.resolve("projects"), workspaces.resolve("projects"))) {
            holdingAHarness(ordinary.resolve("project"));
            for (var name : List.of(OWN, Agent.MAIN_AGENT_NAME)) {
                linkCodingFolderOf(name, ordinary);
                assertWorks(name, "project", ordinary.resolve("project"));
            }
        }
    }

    /** {@code acp.workdir} is the operator's own choice of folder, and no link leads the run anywhere. */
    @Test
    void aConfinedRunWorksInAnotherAgentsWorkspaceThatAcpWorkdirNamesWithNoLink() throws Exception {
        assumeASandbox();
        var theirs = workspaceOf(OTHER);
        holdingAHarness(theirs.resolve("project"));
        ConfigService.set(SubagentSpawnTool.ACP_WORKDIR_KEY, theirs.toString());
        for (var name : List.of(OWN, Agent.MAIN_AGENT_NAME)) assertWorks(name, "project", theirs.resolve("project"));

        var up = link(base.resolve("up"), theirs);
        ConfigService.set(SubagentSpawnTool.ACP_WORKDIR_KEY, up.toString());
        assertRefused(OWN, inFolder("project"), into(up.resolve("project"), theirs, OTHER));
        assertWorks(OTHER, "project", theirs.resolve("project"));
    }

    /** The default: {@code subagent.acp.sandbox} is off, and no link is judged. */
    @Test
    void aRunTheSandboxLeavesAloneWorksBehindALinkIntoAnotherAgentsWorkspace() throws Exception {
        assumeASandbox();
        ConfigService.set(HarnessSandbox.ACP_SANDBOX_KEY, "false");
        var theirs = workspaceOf(OTHER);
        holdingAHarness(theirs.resolve("project"));
        linkCodingFolderOf(OWN, theirs);
        assertWorks(OWN, "project", theirs.resolve("project"));
    }

    /** Only the Main Agent may change them (JF-392), and the run of a custom agent is as much the agent's as its shell. */
    @Test
    void aCustomAgentsConfinedRunIsRefusedALinkToItsCopiesOfTheBuiltInSkills() throws Exception {
        assumeASandbox();
        for (var name : List.of(OWN, Agent.MAIN_AGENT_NAME)) {
            var workspace = workspaceOf(name);
            var skills = workspace.resolve("skills");
            var builtIn = holdingAHarness(skills.resolve("skill-creator"));
            holdingAHarness(builtIn.resolve("references"));
            holdingAHarness(skills);
            var mine = holdingAHarness(skills.resolve("mine"));

            var coding = linkCodingFolderOf(name, builtIn);
            assertBuiltInSkillOf(name, "references", coding, builtIn, builtIn.resolve("references"));
            coding = linkCodingFolderOf(name, skills);
            assertBuiltInSkillOf(name, "skill-creator", coding, builtIn, builtIn);
            assertWorks(name, "mine", mine);
            coding = linkCodingFolderOf(name, workspace);
            assertBuiltInSkillOf(name, "skills", coding, builtIn, skills);
        }

        var files = workspaces.resolve("files");
        var builtIn = holdingAHarness(files.resolve("skills/task-creator"));
        link(workspaceOf(OWN), files);
        linkCodingFolderOf(OWN, files.resolve("skills"));
        assertBuiltInSkillOf(OWN, "task-creator", workspaceOf(OWN).resolve("coding"), builtIn, builtIn);
    }

    /** Wherever a copy leads, a run that may write there, or replace a link on the way, changes the skill the agent loads. */
    @Test
    void aCustomAgentsConfinedRunIsRefusedALinkToWhereItsCopyOfABuiltInSkillReallyIs() throws Exception {
        assumeASandbox();
        for (var name : List.of(OWN, Agent.MAIN_AGENT_NAME)) {
            var workspace = workspaceOf(name);
            var skills = workspace.resolve("skills");
            var named = skills.resolve("skill-creator");
            for (var outside : List.of(workspace, base)) {
                var stuff = holdingAHarness(outside.resolve("stuff"));
                var really = holdingAHarness(stuff.resolve("deeper/skill-creator"));
                holdingAHarness(really.getParent());
                for (var linked : List.of(named, skills)) {
                    deleteTree(skills);
                    if (linked.equals(named)) Files.createDirectory(skills);
                    link(linked, linked.equals(named) ? really : really.getParent());
                    var builtIn = named + ", which leads to " + really;

                    var coding = linkCodingFolderOf(name, outside);
                    assertBuiltInSkillOf(name, "stuff", coding, builtIn, stuff);
                    coding = linkCodingFolderOf(name, stuff);
                    assertBuiltInSkillOf(name, "deeper", coding, builtIn, really.getParent());
                    coding = linkCodingFolderOf(name, really.getParent());
                    assertBuiltInSkillOf(name, "skill-creator", coding, builtIn, really);

                    linkCodingFolderOf(name, outside);
                    assertWorks(name, "stuff-beside", holdingAHarness(outside.resolve("stuff-beside")));
                }
            }

            var really = holdingAHarness(base.resolve("library/skill-creator"));
            var way = holdingAHarness(workspace.resolve("way"));
            link(way.resolve("current"), really.getParent());
            link(skills, way.resolve("current"));
            var coding = linkCodingFolderOf(name, workspace);
            assertBuiltInSkillOf(name, "way", coding, named + ", which leads to " + really, way);
        }
    }

    /** The file tools refuse the agent these names as well: a skill made there would pass for a built-in one. */
    @Test
    void aCustomAgentsConfinedRunIsRefusedALinkToWhereABuiltInSkillItHasNoCopyOfWouldBe() throws Exception {
        assumeASandbox();
        var workspace = workspaceOf(OWN);
        var skills = Files.createDirectories(workspace.resolve("skills"));
        var coding = linkCodingFolderOf(OWN, skills);
        for (var spelled : List.of("jclaw-api", "JCLAW-API")) {
            assertBuiltInSkillOf(OWN, spelled, coding, skills.resolve(spelled), skills.resolve(spelled));
        }
        assertWorks(OWN, "jclaw-api-notes", holdingAHarness(skills.resolve("jclaw-api-notes")));

        var missing = workspace.resolve("not-made-yet");
        link(skills.resolve("task-creator"), missing);
        coding = linkCodingFolderOf(OWN, workspace);
        assertBuiltInSkillOf(OWN, "not-made-yet", coding, skills.resolve("task-creator") + ", which leads to " + missing, missing);
    }

    private void assertBuiltInSkillOf(String agent, String folder, Path coding, Object builtIn, Path behind) throws Exception {
        if (agent.equals(Agent.MAIN_AGENT_NAME)) assertWorks(agent, folder, behind);
        else assertRefused(agent, inFolder(folder), leads(coding.resolve(folder), "to " + behind
                + ", where the run could change " + builtIn + ", a built-in skill that the agent may only read"));
    }

    @Test
    void aConfinedRunWorksInAWorkspacesSkillsFolderThatHoldsNoBuiltInOne() throws Exception {
        assumeASandbox();
        var skills = holdingAHarness(workspaceOf(OWN).resolve("skills"));
        linkCodingFolderOf(OWN, workspaceOf(OWN));
        assertWorks(OWN, "skills", skills);
    }
}
