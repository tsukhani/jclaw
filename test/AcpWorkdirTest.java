import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import jobs.ToolRegistrationJob;
import llm.ProviderRegistry;
import models.Agent;
import models.Message;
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
import tools.HarnessSandbox;
import tools.SubagentSpawnTool;
import utils.SandboxHiddenRoots;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * JCLAW-657 (finding A): the {@code runtime:"acp"} harness runs in a confined
 * working directory, not the backend's CWD (the repo root): its own folder under
 * a configured {@link SubagentSpawnTool#ACP_WORKDIR_KEY}, or under the child
 * agent's own workspace tree when that is unset.
 *
 * <p>The harness stand-in is a POSIX shell script that discards the delivered
 * task on stdin and prints its own working directory with {@code pwd}. With the
 * generic adapter in streaming mode each line is a step, so the run's reply is
 * the harness CWD — which the assertions match against the expected directory.
 */
class AcpWorkdirTest extends TransactionalUnitTest {

    private Path harness;
    private File checkout;

    @BeforeEach
    void setup() throws Exception {
        checkout = Play.applicationPath;
        Fixtures.deleteDatabase();
        EventLogger.clear();
        ConfigService.clearCache();
        ProviderRegistry.refresh();
        new ToolRegistrationJob().doJob();

        harness = Files.createTempFile("jclaw-acp-pwd-", ".sh");
        Files.writeString(harness, "#!/bin/sh\ncat >/dev/null 2>&1\npwd\n");
        harness.toFile().setExecutable(true, false);

        // Stream the generic adapter (one step per line) so the reply is the pwd.
        ConfigService.set(SubagentSpawnTool.ACP_COMMAND_KEY, harness.toString());
        ConfigService.set(SubagentSpawnTool.ACP_HARNESS_KEY, "generic");
        ConfigService.set(SubagentSpawnTool.ACP_MODE_KEY, "json");
    }

    @AfterEach
    void teardown() throws Exception {
        Play.applicationPath = checkout;
        EventLogger.clear();
        ConfigService.set(HarnessSandbox.ACP_SANDBOX_KEY, "");
        ConfigService.set(SubagentSpawnTool.ACP_WORKDIR_KEY, "");
        if (harness != null) Files.deleteIfExists(harness);
    }

    /** A new folder in {@code within}, whose {@code below} holds the stand-in harness and what it reads. */
    private static Path holding(Path within, String below) throws Exception {
        var made = Files.createDirectories(within.resolve("jf1528-" + UUID.randomUUID())).toRealPath();
        var folder = Files.createDirectories(made.resolve(below));
        Files.writeString(folder.resolve("harness.sh"),
                "cat > /dev/null\necho \"$(cat key.txt)\"\n{ echo mine > new.txt; } 2>/dev/null && echo wrote\n");
        Files.writeString(folder.resolve("key.txt"), "jf1528-key\n");
        return made;
    }

    /**
     * The checkout's {@code logs/}, which stays hidden from a run as a folder the JVM works beside, with JClaw's own folder
     * elsewhere: a confined run works in no folder of JClaw's program (JF-1574).
     */
    private Path hiddenApartFromJClawsProgram() throws Exception {
        Play.applicationPath = harness.resolveSibling("jf1574-no-install-" + UUID.randomUUID()).toFile();
        return Files.createDirectories(checkout.toPath().resolve("logs"));
    }

    /** Has every run start {@code harness.sh} in its own folder, confined, with {@code parent} as {@code acp.workdir}. */
    private static void confineRunsOf(String parent) {
        var ready = HarnessSandbox.availability();
        assumeTrue(ready.available(), "no working sandbox here: " + ready.reason());
        ConfigService.set(HarnessSandbox.ACP_SANDBOX_KEY, "true");
        ConfigService.set(SubagentSpawnTool.ACP_COMMAND_KEY, "/bin/sh harness.sh");
        ConfigService.set(SubagentSpawnTool.ACP_WORKDIR_KEY, parent);
    }

    private static String inFolder(String name) {
        return "{\"task\":\"read it\",\"runtime\":\"acp\",\"folder\":\"" + name + "\"}";
    }

    private void assertRefused(String agent, String request, Path named, Path hidden, Path behind) throws Exception {
        assertRefusedSaying("sandbox: " + named + ", the folder the coding run would work in, leads through a link into " + hidden
                + ", which a confined run may not read. Replace the link with a real folder, and start the run again",
                agent, request, behind);
    }

    private void assertRefusedSaying(String reason, String agent, String request, Path behind) throws Exception {
        var run = JsonParser.parseString(spawnRaw(agent, request)).getAsJsonObject();

        assertEquals("FAILED", run.get("status").getAsString(), run.toString());
        assertEquals(reason, run.get("error").getAsString());
        assertFalse(run.toString().contains("jf1528-key"), run.toString());
        assertFalse(Files.exists(behind.resolve("new.txt")), "the run wrote in " + behind);
    }

    @Test
    void aConfinedRunWhoseParentFolderIsALinkIntoAHiddenFolderIsRefused() throws Exception {
        confineRunsOf("");
        var logs = SandboxHiddenRoots.canonical(Play.applicationPath.toPath().resolve("logs"));
        var made = holding(logs, "vault");
        var workspace = Files.createDirectories(AgentService.workspacePath("jf1528-parent"));
        try {
            var coding = Files.createSymbolicLink(workspace.resolve("coding"), made);
            assertRefused("jf1528-parent", inFolder("vault"), coding.resolve("vault"), logs, made.resolve("vault"));
        } finally {
            deleteTree(workspace);
            deleteTree(made);
        }
    }

    @Test
    void aConfinedRunWhoseOwnFolderIsALinkIntoAHiddenFolderIsRefused() throws Exception {
        var parent = Files.createDirectories(WorkspaceFiles.workspaceRoot()).toRealPath();
        confineRunsOf(parent.toString());
        var staging = SandboxHiddenRoots.canonical(WorkspaceFiles.skillStagingRoot());
        var made = holding(staging, "vault");
        var link = parent.resolve(made.getFileName());
        try {
            Files.createSymbolicLink(link, made.resolve("vault"));
            assertRefused("jf1528-own", inFolder(link.getFileName().toString()), link, staging, made.resolve("vault"));
        } finally {
            Files.deleteIfExists(link);
            deleteTree(made);
        }
    }

    @Test
    void aConfinedRunOfAnAgentWhoseWorkspaceIsALinkIntoAHiddenFolderIsRefused() throws Exception {
        assertRefusedBehindALinkedWorkspace("jf1528-agent", inFolder("vault"), "vault");
    }

    @Test
    void aConfinedRunInANewFolderOfAnAgentWhoseWorkspaceIsALinkIntoAHiddenFolderIsRefused() throws Exception {
        assertRefusedBehindALinkedWorkspace("jf1528-agent-new", "{\"task\":\"read it\",\"runtime\":\"acp\"}", "read-it");
    }

    @Test
    void aConfinedRunInANamedFolderNotMadeYetOfAnAgentWhoseWorkspaceIsALinkIntoAHiddenFolderIsRefused() throws Exception {
        assertRefusedBehindALinkedWorkspace("jf1528-agent-named", inFolder("not-made-yet"), "not-made-yet");
    }

    private void assertRefusedBehindALinkedWorkspace(String agent, String request, String folder) throws Exception {
        confineRunsOf("");
        var staging = SandboxHiddenRoots.canonical(WorkspaceFiles.skillStagingRoot());
        var made = holding(staging, "coding/vault");
        var workspace = Files.createDirectories(WorkspaceFiles.workspaceRoot()).toRealPath().resolve(agent);
        // Made first: no agent is created at such a link (JF-1568).
        AgentService.create(agent, "test-provider", "test-model");
        deleteTree(workspace);
        try {
            Files.createSymbolicLink(workspace, made);
            assertRefused(agent, request, workspace.resolve("coding").resolve(folder), staging, made.resolve("coding").resolve(folder));
            try (var left = Files.list(made.resolve("coding"))) {
                assertEquals(List.of(made.resolve("coding/vault")), left.toList(), "the refused run left something behind");
            }
        } finally {
            Files.deleteIfExists(workspace);
            deleteTree(made);
        }
    }

    @Test
    void aConfinedRunWhoseParentFolderIsALinkIntoASecretFolderOfTheHomeFolderIsRefused() throws Exception {
        var made = holding(Files.createDirectories(Play.applicationPath.toPath().resolve("tmp")), ".ssh/vault");
        var home = System.getProperty("user.home");
        try {
            var code = Files.createSymbolicLink(made.resolve("code"), made.resolve(".ssh"));
            confineRunsOf("~/code");
            System.setProperty("user.home", made.toString());
            assertRefusedSaying("sandbox: " + code.resolve("vault") + ", the folder the coding run would work in, is or lies in "
                    + made.resolve(".ssh") + " (links on the way: " + code + "), a place for secrets that a confined run may not"
                    + " read. Give the run a folder of its own, such as a project folder, and start it again",
                    "jf1528-secret", inFolder("vault"), made.resolve(".ssh/vault"));
        } finally {
            System.setProperty("user.home", home);
            deleteTree(made);
        }
    }

    /** macOS opens a file by its name in another letter case, or with an accent in its other Unicode form. */
    @Test
    @EnabledOnOs(OS.MAC)
    void aConfinedRunWorksInAFolderBelowAHiddenOneNamedInAnotherLetterCase() throws Exception {
        var made = holding(hiddenApartFromJClawsProgram(), "vault");
        try {
            var otherCase = made.getParent().resolveSibling("LOGS").resolve(made.getFileName());
            assumeTrue(Files.exists(otherCase), "this volume tells letter cases apart");
            confineRunsOf(otherCase.toString());
            assertEquals("jf1528-key\nwrote", spawn("jf1528-case", inFolder("VAULT")).get("reply").getAsString().strip());
        } finally {
            deleteTree(made);
        }
    }

    @Test
    @EnabledOnOs(OS.MAC)
    void aConfinedRunWorksInAFolderBelowAHiddenOneNamedWithItsAccentInTheOtherUnicodeForm() throws Exception {
        var made = holding(hiddenApartFromJClawsProgram(), "caf\u00e9");
        try {
            confineRunsOf(made.toString());
            assertEquals("jf1528-key\nwrote", spawn("jf1528-accent", inFolder("cafe\u0301")).get("reply").getAsString().strip());
        } finally {
            deleteTree(made);
        }
    }

    @Test
    void aConfinedRunWorksInAFolderWrittenBelowAHiddenOne() throws Exception {
        var made = holding(hiddenApartFromJClawsProgram(), "vault");
        try {
            confineRunsOf(made.toString());
            assertEquals("jf1528-key\nwrote", spawn("jf1528-below", inFolder("vault")).get("reply").getAsString().strip());
        } finally {
            deleteTree(made);
        }
    }

    @Test
    void aConfinedRunWorksInAHomeFolderReachedThroughALinkIntoAHiddenFolder() throws Exception {
        var made = holding(hiddenApartFromJClawsProgram(), "home/code/vault");
        var address = Files.createDirectories(checkout.toPath().resolve("tmp")).toRealPath()
                .resolve(made.getFileName());
        var home = System.getProperty("user.home");
        try {
            Files.createSymbolicLink(address, made.resolve("home"));
            confineRunsOf("~/code");
            System.setProperty("user.home", address.toString());
            assertEquals("jf1528-key\nwrote", spawn("jf1528-home", inFolder("vault")).get("reply").getAsString().strip());
        } finally {
            System.setProperty("user.home", home);
            Files.deleteIfExists(address);
            deleteTree(made);
        }
    }

    /**
     * JF-1241: a run {@code subagent.acp.sandbox} leaves alone starts behind the coding-run fence, which hides JClaw's
     * secret folders and leaves its {@code .claude} writable, and a run it confines reaches neither.
     */
    @Test
    void aRunTheAcpSandboxLeavesAloneWritesJclawsClaudeButNeverReadsItsSecretsAndAConfinedRunReachesNeither()
            throws Exception {
        var ready = HarnessSandbox.availability();
        assumeTrue(ready.available(), "no working sandbox here: " + ready.reason());
        var app = SandboxHiddenRoots.canonical(Play.applicationPath.toPath());
        // A file inside a secret folder: on Linux the folder itself is an empty tmpfs, which lists without error.
        var secret = Files.writeString(Files.createDirectories(KeptSkillFiles.root())
                .resolve("jf1241-secret-" + UUID.randomUUID()), "secret");
        var probe = app.resolve(".claude").resolve("jf1241-run-" + UUID.randomUUID());
        Files.writeString(harness, """
                #!/bin/sh
                cat >/dev/null 2>&1
                if cat '%s' >/dev/null 2>&1; then c=secret-read; else c=secret-refused; fi
                if touch '%s' 2>/dev/null; then w=claude-wrote; else w=claude-refused; fi
                echo "$c $w"
                """.formatted(secret, probe));
        try {
            ConfigService.set(HarnessSandbox.ACP_SANDBOX_KEY, "");
            assertEquals("secret-refused claude-wrote", spawnAcp("jf1241-fenced"));
            assertTrue(Files.deleteIfExists(probe), "the run made " + probe);

            // On Linux a confined run gets a fresh /tmp and an empty home folder, so this stand-in harness, a temp file,
            // cannot start there; JclawRepositorySandboxTest probes the confined profile on Linux instead.
            if (!ready.mechanism().equals("sandbox-exec")) return;
            ConfigService.set(HarnessSandbox.ACP_SANDBOX_KEY, "true");
            assertEquals("secret-refused claude-refused", spawnAcp("jf1241-confined"));
            assertFalse(Files.exists(probe), "a confined run made " + probe);
        } finally {
            Files.deleteIfExists(probe);
            Files.deleteIfExists(secret);
        }
    }

    @Test
    void aConfiguredWorkdirIsTheParentOfEachSessionFolder() throws Exception {
        Path workdir = Files.createTempDirectory("jclaw-acp-wd-");
        try {
            ConfigService.set(SubagentSpawnTool.ACP_WORKDIR_KEY, workdir.toString());

            var reply = spawnAcp("workdir-override");

            var leaf = workdir.getFileName().toString();
            assertTrue(reply.contains(leaf + File.separator + "where-are-you"),
                    "the harness pwd (%s) must be the session folder under the configured parent (…/%s/where-are-you)"
                            .formatted(reply, leaf));
        } finally {
            deleteTree(workdir);
        }
    }

    @Test
    void aNamedFolderIsCreatedThenContinuedIn() throws Exception {
        Path workdir = Files.createTempDirectory("jclaw-acp-wd-");
        try {
            ConfigService.set(SubagentSpawnTool.ACP_WORKDIR_KEY, workdir.toString());

            var first = spawn("folder-new", "{\"task\":\"where-are-you\",\"runtime\":\"acp\",\"folder\":\"fibonacci\"}");
            var second = spawn("folder-again", "{\"task\":\"a later task\",\"runtime\":\"acp\",\"folder\":\"fibonacci\"}");

            var firstDir = first.get("reply").getAsString().strip();
            assertTrue(firstDir.endsWith(File.separator + "fibonacci"), "the run works in the named folder: " + firstDir);
            assertEquals(firstDir, second.get("reply").getAsString().strip(),
                    "the second run continues in the first run's folder");
            assertTrue(stepsOf(first).stream().anyMatch(s -> s.startsWith("new folder ")), stepsOf(first).toString());
            assertTrue(stepsOf(second).stream().anyMatch(s -> s.startsWith("continuing in ")), stepsOf(second).toString());
        } finally {
            deleteTree(workdir);
        }
    }

    @Test
    void anUnnamedRunFailsWhenItsFolderCannotBeCreated() throws Exception {
        // A parent under a file: the setting's shape is valid, and creating the folder still fails.
        Path blocker = Files.createTempFile("jclaw-acp-not-a-dir-", ".txt");
        try {
            ConfigService.set(SubagentSpawnTool.ACP_WORKDIR_KEY, blocker.resolve("coding").toString());

            var run = JsonParser.parseString(
                    spawnRaw("workdir-unusable", "{\"task\":\"where-are-you\",\"runtime\":\"acp\"}")).getAsJsonObject();

            assertEquals("FAILED", run.get("status").getAsString(), run.toString());
            assertEquals("no folder could be created for the coding run under '" + blocker.resolve("coding") + "' ("
                    + blocker.toRealPath() + " is not a folder); check acp.workdir in Settings, Coding", run.get("error").getAsString());
            assertFalse(run.toString().contains(System.getProperty("user.dir")),
                    "the harness must not have started in the server's own directory: " + run);
            JPA.em().clear();
            SubagentRun row = SubagentRun.findById(Long.parseLong(run.get("run_id").getAsString()));
            assertNull(row.workdir);
            assertEquals("acp", row.runtime, "a run that failed before it got a folder is still recorded as a coding run");
        } finally {
            Files.deleteIfExists(blocker);
        }
    }

    /** With the sandbox off, as with it on: JClaw makes and removes a run's folder in the open folder above. */
    @Test
    @EnabledOnOs({OS.MAC, OS.LINUX})
    void aRunInAFolderJClawMayNotReadFailsNamingTheFolder() throws Exception {
        assumeFalse(HarnessSandbox.runsAsRoot(), "root may read every folder");
        var workdir = Files.createTempDirectory("jclaw-acp-wd-").toRealPath();
        var there = Files.createDirectory(workdir.resolve("there"));
        try {
            ConfigService.set(SubagentSpawnTool.ACP_WORKDIR_KEY, workdir.toString());
            Files.setPosixFilePermissions(there, PosixFilePermissions.fromString("-wx------"));

            var run = JsonParser.parseString(spawnRaw("folder-unreadable", inFolder("there"))).getAsJsonObject();

            assertEquals("coding folder 'there' could not be opened: JClaw may not read the folder " + there,
                    run.get("error").getAsString());
        } finally {
            Files.setPosixFilePermissions(there, PosixFilePermissions.fromString("rwx------"));
            deleteTree(workdir);
        }
    }

    @Test
    void aFolderMustBeOneNameAndNeedsTheAcpRuntime() throws Exception {
        var asPath = spawnRaw("folder-path", "{\"task\":\"x\",\"runtime\":\"acp\",\"folder\":\"../outside\"}");
        assertTrue(asPath.startsWith("Error:") && asPath.contains("one folder name"), asPath);

        var nativeRuntime = spawnRaw("folder-native", "{\"task\":\"x\",\"folder\":\"fibonacci\"}");
        assertTrue(nativeRuntime.startsWith("Error:") && nativeRuntime.contains("runtime=\"acp\""), nativeRuntime);
    }

    @Test
    void defaultWorkdirIsUnderTheAgentWorkspace() throws Exception {
        // No ACP_WORKDIR_KEY set — the harness must run under the workspace tree,
        // NOT the backend CWD (the repo root), so a real harness's writes are scoped.
        var reply = spawnAcp("workdir-default");

        var rootLeaf = AgentService.workspaceRoot().getFileName().toString();
        assertTrue(reply.contains(File.separator + rootLeaf + File.separator),
                "the harness pwd (%s) must sit under the agent workspace tree (…/%s/…)"
                        .formatted(reply, rootLeaf));
        // JCLAW-666: sessions land in a per-task directory under coding/.
        assertTrue(reply.contains(File.separator + "coding" + File.separator + "where-are-you"),
                "the harness pwd (%s) must be the per-session coding/<slug> directory"
                        .formatted(reply));
    }

    @Test
    void codingSlugIsDeterministicFilenameSafeAndBounded() {
        assertEquals("create-fibonacci-program",
                SubagentSpawnTool.codingSlug("Create Fibonacci program!"));
        assertEquals("session", SubagentSpawnTool.codingSlug("!!!"));
        assertEquals("session", SubagentSpawnTool.codingSlug(null));
        var longSlug = SubagentSpawnTool.codingSlug("a".repeat(80) + " tail");
        assertTrue(longSlug.length() <= 40, "bounded: " + longSlug);
        assertEquals(SubagentSpawnTool.codingSlug("same  task"),
                SubagentSpawnTool.codingSlug("same-task"));
    }

    @Test
    void collidingSessionsGetSuffixedDirectories() throws Exception {
        // Two runs with the same task must NOT share a directory: the second
        // resolves to <slug>-2 (an existing session dir is never reused).
        var first = spawnAcp("workdir-collide-a");
        var second = spawnAcp("workdir-collide-b");
        assertTrue(first.contains("where-are-you"), "first run in the slug dir: " + first);
        assertTrue(second.contains("where-are-you"),
                "second run still under the slug family: " + second);
        assertNotEquals(first.strip(), second.strip(),
                "colliding sessions must get distinct directories");
    }

    /** Spawn a synchronous acp run and return the child reply (the harness pwd). */
    private String spawnAcp(String parentName) throws Exception {
        return spawn(parentName, "{\"task\":\"where-are-you\",\"runtime\":\"acp\"}").get("reply").getAsString();
    }

    /** Spawn with {@code argsJson} and return the parsed result of a run that must complete. */
    private JsonObject spawn(String parentName, String argsJson) throws Exception {
        var json = JsonParser.parseString(spawnRaw(parentName, argsJson)).getAsJsonObject();
        assertEquals("COMPLETED", json.get("status").getAsString(),
                "the confined acp run must report COMPLETED");
        return json;
    }

    /** The persisted transcript lines of the run {@code result} describes. */
    private static List<String> stepsOf(JsonObject result) {
        JPA.em().clear();
        SubagentRun run = SubagentRun.findById(Long.parseLong(result.get("run_id").getAsString()));
        List<Message> steps = Message.find("conversation = ?1 AND messageKind = ?2",
                run.childConversation, SubagentSpawnTool.MESSAGE_KIND_CODINGRUN_STEP).fetch();
        return steps.stream().map(m -> m.content).toList();
    }

    private static void deleteTree(Path root) throws Exception {
        try (var walk = Files.walk(root)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
        }
    }

    /** Spawn with {@code argsJson} under an acp-granted agent, made if it is missing, and return the tool's raw result. */
    private String spawnRaw(String parentName, String argsJson) throws Exception {
        var made = Agent.findByName(parentName);
        var parent = made == null ? AgentService.create(parentName, "test-provider", "test-model") : made;
        parent.enabled = true;
        parent.acpAllowed = true;
        parent.save();
        ConversationService.create(parent, "web", "u-" + parentName);
        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();

        var parentId = parent.id;
        var resultRef = new AtomicReference<String>();
        var errorRef = new AtomicReference<Exception>();
        var thread = Thread.ofVirtual().start(() -> {
            try {
                var p = Tx.run(() -> (Agent) Agent.findById(parentId));
                var tool = new SubagentSpawnTool();
                resultRef.set(tool.execute(argsJson, p));
            } catch (Exception e) {
                errorRef.set(e);
            }
        });
        thread.join(30_000);
        assertFalse(thread.isAlive(), "acp spawn must complete within 30s");
        if (errorRef.get() != null) throw errorRef.get();
        return resultRef.get();
    }
}
