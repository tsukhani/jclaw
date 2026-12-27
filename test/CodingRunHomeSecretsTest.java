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
import services.Tx;
import tools.HarnessAdapter;
import tools.HarnessSandbox;
import tools.LockedMountCheck;
import tools.PiAdapter;
import tools.SubagentSpawnTool;
import utils.TestJvm;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * JF-1538: a coding run {@code subagent.acp.sandbox} confines is refused a folder that is, lies in or holds one of the
 * home folder's secrets, and works in any other folder there. The home folder is a stand-in with made-up contents.
 */
class CodingRunHomeSecretsTest extends TransactionalUnitTest {

    private static final String SECRET = "jf1538-made-up";
    private static final String IS_IN = "is or lies in";
    private static final String HOLDS = "holds";

    /** Holds {@link #home}. Under the checkout: a run's own {@code /tmp} on Linux would hide the files whatever the sandbox does. */
    private Path base;
    private Path home;
    private Path key;
    private Path cloud;
    private String userHome;
    private File checkout;

    /** {@code .aws}, {@code .gnupg} and {@code .kube} are left out, as on a machine that never had one. */
    @BeforeEach
    void setUp() throws Exception {
        Fixtures.deleteDatabase();
        EventLogger.clear();
        ConfigService.clearCache();
        ProviderRegistry.refresh();
        new ToolRegistrationJob().doJob();
        ShellSandboxDefaults.reset();
        ConfigService.set(HarnessSandbox.ACP_SANDBOX_KEY, "true");
        ConfigService.set(SubagentSpawnTool.ACP_COMMAND_KEY, "/bin/sh harness.sh");
        ConfigService.set(SubagentSpawnTool.ACP_HARNESS_KEY, "generic");
        ConfigService.set(SubagentSpawnTool.ACP_MODE_KEY, "json");

        base = Files.createDirectories(Play.applicationPath.toPath()
                .resolve("tmp/test-coding-run-home/" + TestJvm.number() + "/" + UUID.randomUUID())).toRealPath();
        home = Files.createDirectory(base.resolve("operator"));
        key = secret(".ssh/id_test");
        cloud = secret(".config/gcloud/credentials.db");
        secret(".netrc");
        userHome = System.getProperty("user.home");
        System.setProperty("user.home", home.toString());
        // No install at all: a confined run works in no folder of JClaw's program, as the checkout is (JF-1574).
        checkout = Play.applicationPath;
        Play.applicationPath = base.resolve("no-install").toFile();
    }

    @AfterEach
    void tearDown() throws Exception {
        Play.applicationPath = checkout;
        System.setProperty("user.home", userHome);
        for (var name : List.of(HarnessSandbox.ACP_SANDBOX_KEY, SubagentSpawnTool.ACP_WORKDIR_KEY)) ConfigService.set(name, "");
        ShellSandboxDefaults.reset();
        EventLogger.clear();
        removeAll(base);
    }

    private static void removeAll(Path folder) throws IOException {
        try (var files = Files.walk(folder)) {
            for (var p : files.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
        }
    }

    private Path secret(String name) throws IOException {
        var file = home.resolve(name);
        Files.createDirectories(file.getParent());
        return Files.writeString(file, SECRET + "\n");
    }

    /** Every path in {@link #base} with what each file holds, to show that a refused run changed nothing. */
    private Map<Path, String> allFiles() throws IOException {
        try (var files = Files.walk(base)) {
            return files.collect(Collectors.toUnmodifiableMap(p -> p, p -> {
                try {
                    return Files.isRegularFile(p) ? Files.readString(p) : "";
                } catch (IOException e) {
                    throw new AssertionError(e);
                }
            }));
        }
    }

    private static void assumeSandbox() {
        var ready = HarnessSandbox.availability();
        assumeTrue(ready.available(), "no working sandbox here: " + ready.reason());
    }

    private static List<String> wrap(Path folder) {
        return HarnessSandbox.wrap(List.of("true"), folder.toFile(), List.of(), HarnessSandbox.ACP_SANDBOX_KEY, false);
    }

    /** Judged before any sandbox is looked for, so it is measured on every host. */
    private static void assertRefused(Path folder, String relation, Path secret, Path... links) {
        var refused = assertThrows(HarnessSandbox.SandboxUnavailableException.class, () -> wrap(folder), folder.toString());
        assertEquals(refusal(folder, relation, secret, links), refused.getMessage());
    }

    private static String refusal(Path folder, String relation, Path secret, Path... links) {
        var way = links.length == 0 ? "" : " (links on the way: "
                + Stream.of(links).map(Path::toString).collect(Collectors.joining(", ")) + ")";
        return "sandbox: " + folder + ", the folder the coding run would work in, " + relation + " " + secret + way
                + ", a place for secrets that a confined run may not read. Give the run a folder of its own, such as a project"
                + " folder, and start it again";
    }

    /** Whether or not a run could start there: this host may have no sandbox, and a link may lead to another hidden folder. */
    private static void assertAccepted(Path folder) {
        try {
            wrap(folder);
        } catch (HarnessSandbox.SandboxUnavailableException e) {
            assertFalse(e.getMessage().contains("a place for secrets"), e.getMessage());
        }
    }

    /** Moves {@code folder} to {@code to} and leaves a link there that says {@code target}. */
    private static void moveBehindLink(Path folder, Path to, String target) throws IOException {
        Files.createDirectories(to.getParent());
        Files.move(folder, to);
        Files.createSymbolicLink(folder, Path.of(target));
    }

    @Test
    void aConfinedRunWhoseFolderIsOrLiesInASecretOfTheHomeFolderIsRefusedWhetherOrNotTheSecretExists() {
        assertEquals(List.of(".ssh", ".aws", ".gnupg", ".config/gcloud", ".kube", ".netrc"), HarnessSandbox.homeSecrets());
        for (var name : HarnessSandbox.homeSecrets()) {
            var secret = home.resolve(name);
            for (var folder : List.of(secret, secret.resolve("run"), secret.resolve("a/run"))) assertRefused(folder, IS_IN, secret);
        }
    }

    @Test
    void aConfinedRunWhoseFolderHoldsASecretOfTheHomeFolderIsRefusedWhetherOrNotTheSecretExists() throws Exception {
        for (var folder : List.of(home, base, Path.of("/"))) assertRefused(folder, HOLDS, home.resolve(".ssh"));
        assertRefused(home.resolve(".config"), HOLDS, home.resolve(".config/gcloud"));

        removeAll(home);
        for (var folder : List.of(home, base, Path.of("/"))) assertRefused(folder, HOLDS, home.resolve(".ssh"));
        assertRefused(home.resolve(".config"), HOLDS, home.resolve(".config/gcloud"));
    }

    @Test
    void aFolderWhoseNameOnlyLooksLikeASecretsIsAcceptedAndSoIsOneBesideIt() {
        for (var name : List.of("project", ".ssh-notes", ".sshd", "ssh", "project/.ssh", ".config/gcloud2", ".config/project")) {
            assertAccepted(home.resolve(name));
        }
        assertAccepted(base.resolve("operator2"));
    }

    @Test
    void aRunTheSandboxLeavesAloneIsRefusedNoFolder() {
        ConfigService.set(HarnessSandbox.ACP_SANDBOX_KEY, "");
        for (var folder : List.of(home, key.getParent())) assertEquals(List.of("true"), wrap(folder));
    }

    @Test
    void whereASecretIsALinkTheFoldersThatHoldTheLinkOrWhatItLeadsToAreRefused() throws Exception {
        var ssh = home.resolve(".ssh");
        var kept = home.resolve("dotfiles/ssh");
        moveBehindLink(ssh, kept, "dotfiles/ssh");

        for (var folder : List.of(kept, kept.resolve("run"))) assertRefused(folder, IS_IN, ssh, ssh);
        for (var folder : List.of(kept.getParent(), home, base)) assertRefused(folder, HOLDS, ssh, ssh);
        assertRefused(ssh, IS_IN, ssh, ssh);
        for (var name : List.of("project", "dotfiles/vim")) assertAccepted(home.resolve(name));
    }

    /** {@code dotfiles} and {@code links} each hold one link of several, and neither the secret nor its own name. */
    @Test
    void aConfinedRunWhoseFolderHoldsALinkFurtherAlongTheWayToASecretIsRefused() throws Exception {
        var config = home.resolve(".config");
        moveBehindLink(config, base.resolve("real/config"), "dotfiles/current");
        var current = Files.createSymbolicLink(Files.createDirectory(home.resolve("dotfiles")).resolve("current"),
                Path.of("../links/config"));
        var links = Files.createSymbolicLink(Files.createDirectory(home.resolve("links")).resolve("config"),
                base.resolve("real/config"));

        for (var folder : List.of(current.getParent(), links.getParent(), base.resolve("real/config"))) {
            assertRefused(folder, HOLDS, config.resolve("gcloud"), config, current, links);
        }
        assertAccepted(base.resolve("real/other"));
    }

    /** Whoever may change a folder the target passes through chooses where the link leads. */
    @Test
    void whereASecretIsALinkAFolderItsTargetPassesThroughIsRefused() throws Exception {
        var ssh = home.resolve(".ssh");
        var project = Files.createDirectories(home.resolve("project/src")).getParent();
        moveBehindLink(ssh, home.resolve("keys"), "project/src/../../keys");
        assertTrue(Files.isSameFile(ssh, home.resolve("keys")), "the link leads elsewhere");

        for (var folder : List.of(project, project.resolve("src"))) assertRefused(folder, "is on the way to", ssh, ssh);
        for (var folder : List.of(project.resolve("src/deeper"), home.resolve("other"))) assertAccepted(folder);
    }

    /** What a link leads to may be there for the next run, as an encrypted or network folder is once it is mounted. */
    @Test
    void whereASecretIsALinkThatLeadsNowhereTheFolderItWouldLeadToIsRefused() throws Exception {
        var kube = Files.createSymbolicLink(home.resolve(".kube"), Path.of("Private/kube"));

        assertRefused(kube, IS_IN, kube, kube);
        assertRefused(home.resolve("Private/kube"), IS_IN, kube, kube);
        assertRefused(home.resolve("Private"), HOLDS, kube, kube);
        assertAccepted(home.resolve("project"));
    }

    /** No program follows a link that leads to itself, so it makes no other folder a secret one. */
    @Test
    void whereASecretIsALinkToItselfAnOrdinaryFolderIsAccepted() throws Exception {
        Files.createSymbolicLink(home.resolve(".aws"), Path.of(".aws"));
        Files.createSymbolicLink(home.resolve(".gnupg"), Path.of(".kube"));
        Files.createSymbolicLink(home.resolve(".kube"), Path.of(".gnupg"));

        assertAccepted(home.resolve("project"));
    }

    @Test
    void aHomeFolderReachedThroughALinkIsJudgedByWhereItIs() throws Exception {
        var address = Files.createSymbolicLink(Files.createDirectory(base.resolve("homes")).resolve("operator"), home);
        System.setProperty("user.home", address.toString());
        var ssh = address.resolve(".ssh");

        for (var folder : List.of(address, home, base, address.getParent())) assertRefused(folder, HOLDS, ssh, address);
        assertRefused(home.resolve(".ssh/run"), IS_IN, ssh, address);
        for (var folder : List.of(address.resolve("project"), home.resolve("project"))) assertAccepted(folder);
    }

    @Test
    void theRefusalNamesTheLinkInTheRunsOwnFolderThatLeadsToTheSecret() throws Exception {
        var code = Files.createSymbolicLink(base.resolve("code"), key.getParent());
        var away = Files.createSymbolicLink(base.resolve("away"), home);

        for (var folder : List.of(code, code.resolve("run"))) assertRefused(folder, IS_IN, home.resolve(".ssh"), code);
        assertRefused(away, HOLDS, home.resolve(".ssh"), away);
        assertAccepted(away.resolve("project"));
    }

    /** macOS opens a folder by its name in another letter case or Unicode form, and makes a missing one under it. */
    @Test
    @EnabledOnOs(OS.MAC)
    void onMacAConfinedRunIsRefusedASecretNamedInAnotherSpelling() throws Exception {
        assumeTrue(Files.exists(home.resolve(".SSH")), "this volume tells letter cases apart");

        assertRefused(home.resolve(".SSH"), IS_IN, home.resolve(".ssh"));
        assertRefused(home.resolve(".Kube/run"), IS_IN, home.resolve(".kube"));
        assertRefused(home.resolve(".CONFIG"), HOLDS, home.resolve(".config/gcloud"));
        assertRefused(home.resolve(".CONFIG/GCLOUD"), IS_IN, home.resolve(".config/gcloud"));

        // A long s and the one letter for "fi": of a missing secret, only its name can tell.
        removeAll(home);
        for (var folder : List.of(".\u017fsh", ".\u017fsh/run")) assertRefused(home.resolve(folder), IS_IN, home.resolve(".ssh"));
        assertRefused(home.resolve(".con\ufb01g"), HOLDS, home.resolve(".config/gcloud"));
        assertRefused(home.resolve(".con\ufb01g/gcloud"), IS_IN, home.resolve(".config/gcloud"));

        Files.createDirectory(home);
        var aws = Files.createSymbolicLink(home.resolve(".aws"), Path.of("caf\u00e9/aws"));
        assertRefused(home.resolve("cafe\u0301"), HOLDS, aws, aws);
    }

    /** The volume that holds the home folder has a second name for each of its folders. */
    @Test
    @EnabledOnOs(OS.MAC)
    void onMacAConfinedRunIsRefusedASecretUnderTheDataVolumesName() {
        var otherName = Path.of("/System/Volumes/Data" + home);
        assumeTrue(Files.exists(otherName), "this Mac has no such name for " + home);

        assertRefused(otherName, HOLDS, home.resolve(".ssh"));
        assertRefused(otherName.resolve(".ssh"), IS_IN, home.resolve(".ssh"));
        assertRefused(otherName.resolve(".kube/run"), IS_IN, home.resolve(".kube"));
        assertAccepted(otherName.resolve("project"));
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    void onLinuxAFolderInAnotherLetterCaseIsAnotherFolder() {
        for (var name : List.of(".SSH", ".KUBE", ".CONFIG")) assertAccepted(home.resolve(name));
    }

    /** The secrets such a folder held would be hidden from the run, but on macOS it could write beside them. */
    @Test
    void noHarnessDeclaresAFolderThatIsLiesInOrHoldsASecretOfTheHomeFolder() throws Exception {
        var registered = Class.forName("tools.SubagentAcpRunner").getDeclaredField("HARNESS_ADAPTERS");
        registered.setAccessible(true);
        // What an earlier class registered as a stand-in lies in no package.
        var declared = ((Map<?, ?>) registered.get(null)).values().stream().map(HarnessAdapter.class::cast)
                .filter(a -> a.getClass().getPackageName().equals("tools"))
                .flatMap(a -> a.sandboxAllowances().stream()).sorted().toList();

        assertEquals(List.of(".claude", ".claude.json", ".config/pi", ".pi"), declared);
        for (var allowance : declared) assertAccepted(home.resolve(allowance));
    }

    /** Each run reads what it can and tries again once it has renamed the folder above, or prints that it was refused. */
    @Test
    @EnabledOnOs({OS.MAC, OS.LINUX})
    void noConfinedRunReadsASecretFromAFolderThatIsOrHoldsIt() throws Exception {
        assumeSandbox();
        var before = allFiles();
        var folders = List.of(key.getParent(), cloud.getParent(), home, base, home.resolve(".config"));
        var outcomes = new LinkedHashMap<Path, String>();
        for (var folder : folders) {
            var script = "cat '" + key + "' '" + cloud + "' 2>/dev/null\n"
                    + "cd '" + home + "' && mv .ssh moved 2>/dev/null; mv .config/gcloud .config/moved 2>/dev/null\n"
                    + "cat moved/id_test .config/moved/credentials.db 2>/dev/null; true\n";
            try {
                outcomes.put(folder, CodingRunProbe.confined(folder, List.of(), script).output());
            } catch (HarnessSandbox.SandboxUnavailableException _) {
                outcomes.put(folder, "REFUSED");
            }
        }
        assertEquals(folders.stream().collect(Collectors.toUnmodifiableMap(f -> f, _ -> "REFUSED")), outcomes);
        assertEquals(before, allFiles());
    }

    @Test
    @EnabledOnOs({OS.MAC, OS.LINUX})
    void aConfinedRunInAnOrdinaryFolderBelowTheHomeFolderWorksThereAndReadsNoSecret() throws Exception {
        assumeSandbox();
        for (var name : List.of("project", ".ssh-notes", ".config/project")) {
            var folder = Files.createDirectories(home.resolve(name));
            var notes = Files.writeString(folder.resolve("notes.txt"), "mine\n");
            var script = "cat '" + notes + "'; echo new > new.txt\n"
                    + "cat '" + key + "' '" + cloud + "' 2>/dev/null || echo not-read\n";

            assertEquals(new CodingRunProbe.Outcome(0, "mine\nnot-read\n"), CodingRunProbe.confined(folder, List.of(), script), name);
            assertEquals("new\n", Files.readString(folder.resolve("new.txt")), name);
        }
    }

    /** A folder of the harness's, then the run's own, a link to a secret by the time bwrap binds it (JF-1491). */
    @Test
    @EnabledOnOs(OS.LINUX)
    void aConfinedRunDoesNotStartOnceAFolderItIsGivenLeadsToASecret() throws Exception {
        assumeSandbox();
        var own = Files.createDirectory(home.resolve("project"));
        var state = Files.createDirectory(home.resolve(".config/pi"));
        var outcomes = new LinkedHashMap<Path, CodingRunProbe.Outcome>();
        for (var folder : List.of(state, own)) {
            var script = "cat '" + folder.resolve(key.getFileName()) + "' 2>/dev/null || echo not-read";
            var argv = HarnessSandbox.wrap(List.of("/bin/sh", "-c", script), own.toFile(), new PiAdapter(), false);
            assertEquals(new CodingRunProbe.Outcome(0, "not-read\n"), CodingRunProbe.start(argv, own), "with nothing swapped");

            moveBehindLink(folder, base.resolve("aside"), folder.getParent().relativize(key.getParent()).toString());
            outcomes.put(folder, CodingRunProbe.start(argv, own));
            Files.delete(folder);
            Files.move(base.resolve("aside"), folder);
        }
        var refused = new CodingRunProbe.Outcome(LockedMountCheck.EXIT_STATUS, LockedMountCheck.REFUSAL + "\n");
        assertEquals(Map.of(state, refused, own, refused), outcomes);
    }

    /** The whole route, from a spawn that names the folder, with the home folder as every run's parent folder. */
    @Test
    void aSpawnIntoASecretOfTheHomeFolderIsRefusedAndMakesNothing() throws Exception {
        assumeSandbox();
        Files.writeString(key.resolveSibling("harness.sh"), "cat > /dev/null\ncat id_test\n");
        ConfigService.set(SubagentSpawnTool.ACP_WORKDIR_KEY, "~");

        assertSpawnRefused(inFolder(".ssh"), refusal(home.resolve(".ssh"), IS_IN, home.resolve(".ssh")));
        assertSpawnRefused(inFolder(".kube"), refusal(home.resolve(".kube"), IS_IN, home.resolve(".kube")));
        assertSpawnRefused(inFolder(".config"), refusal(home.resolve(".config"), HOLDS, home.resolve(".config/gcloud")));

        ConfigService.set(SubagentSpawnTool.ACP_WORKDIR_KEY, "~/.aws/runs");
        assertSpawnRefused("{\"task\":\"read it\",\"runtime\":\"acp\"}",
                refusal(home.resolve(".aws/runs/read-it"), IS_IN, home.resolve(".aws")));
    }

    /** The folder would be made where the link leads, inside the secret, which the path as written does not show. */
    @Test
    void aSpawnWhoseParentFolderIsALinkToAPlaceBelowASecretIsRefusedAndMakesNothing() throws Exception {
        assumeSandbox();
        var code = Files.createSymbolicLink(home.resolve("code"), Files.createDirectory(home.resolve(".ssh/sub")));
        ConfigService.set(SubagentSpawnTool.ACP_WORKDIR_KEY, "~/code");

        assertSpawnRefused(inFolder("project"), refusal(code.resolve("project"), IS_IN, home.resolve(".ssh"), code));
    }

    /** The parent folder is the one the home folder lies in. */
    @Test
    void aSpawnIntoTheHomeFolderItselfIsRefusedAndMakesNothing() throws Exception {
        assumeSandbox();
        Files.writeString(home.resolve("harness.sh"), "cat > /dev/null\ncat .ssh/id_test || { mv .ssh moved; cat moved/id_test; }\n");
        ConfigService.set(SubagentSpawnTool.ACP_WORKDIR_KEY, base.toString());

        assertSpawnRefused(inFolder("operator"), refusal(home, HOLDS, home.resolve(".ssh")));
    }

    @Test
    void aSpawnBelowTheHomeFolderWorksInAFolderOfItsOwn() throws Exception {
        assumeSandbox();
        ConfigService.set(SubagentSpawnTool.ACP_WORKDIR_KEY, "~");
        // A program of the system's: a confined run on Linux finds no script in the home folder but those in its own.
        ConfigService.set(SubagentSpawnTool.ACP_COMMAND_KEY, "/usr/bin/touch new.txt");

        for (var request : List.of("{\"task\":\"read it\",\"runtime\":\"acp\"}", inFolder("project"))) {
            var made = home.resolve(request.contains("folder") ? "project" : "read-it");
            var run = spawn(request);

            assertEquals("COMPLETED", run.get("status").getAsString(), run.toString());
            assertTrue(Files.exists(made.resolve("new.txt")), "the run did not write in " + made);
            assertEquals(made.toString(), recorded(run).workdir);
        }
    }

    @Test
    void aSpawnWithTheSandboxOffWorksInAFolderThatHoldsASecret() throws Exception {
        assertSpawnTheSandboxLeavesAloneWorksInDotConfig("");
    }

    /** The spawn comes from the web, which is the operator's own origin. */
    @Test
    void aSpawnOfTheOperatorsWorksInAFolderThatHoldsASecretWhereOnlyUntrustedRunsAreConfined() throws Exception {
        assertSpawnTheSandboxLeavesAloneWorksInDotConfig("untrusted");
    }

    private void assertSpawnTheSandboxLeavesAloneWorksInDotConfig(String sandbox) throws Exception {
        ConfigService.set(HarnessSandbox.ACP_SANDBOX_KEY, sandbox);
        ConfigService.set(SubagentSpawnTool.ACP_WORKDIR_KEY, "~");
        ConfigService.set(SubagentSpawnTool.ACP_COMMAND_KEY, "/usr/bin/touch new.txt");
        var run = spawn(inFolder(".config"));

        assertEquals("COMPLETED", run.get("status").getAsString(), run.toString());
        assertTrue(Files.exists(home.resolve(".config/new.txt")), "the run did not write in .config");
        assertEquals(home.resolve(".config").toString(), recorded(run).workdir);
    }

    private static String inFolder(String name) {
        return "{\"task\":\"read it\",\"runtime\":\"acp\",\"folder\":\"" + name + "\"}";
    }

    private void assertSpawnRefused(String request, String reason) throws Exception {
        var before = allFiles();
        var run = spawn(request);

        assertEquals("FAILED", run.get("status").getAsString(), run.toString());
        assertEquals(reason, run.get("error").getAsString());
        assertEquals(before, allFiles(), "the refused run changed something");
        assertNull(recorded(run).workdir);
    }

    private static SubagentRun recorded(JsonObject run) {
        JPA.em().clear();
        return SubagentRun.findById(run.get("run_id").getAsLong());
    }

    /** Spawns {@code request}'s run under a new agent and returns the tool's result. */
    private static JsonObject spawn(String request) throws Exception {
        var name = "jf1538-" + UUID.randomUUID();
        var parent = AgentService.create(name, "test-provider", "test-model");
        parent.enabled = true;
        parent.acpAllowed = true;
        parent.save();
        ConversationService.create(parent, "web", "u-" + name);
        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();
        var id = parent.id;
        var result = CompletableFuture.supplyAsync(() -> new SubagentSpawnTool().execute(request, Tx.run(() -> (Agent) Agent.findById(id))),
                work -> Thread.ofVirtual().start(work)).get(30, TimeUnit.SECONDS);
        return JsonParser.parseString(result).getAsJsonObject();
    }
}
