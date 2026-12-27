import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import play.Play;
import play.test.UnitTest;
import services.ConfigService;
import services.WorkspaceFiles;
import tools.HarnessSandbox;
import utils.BuiltInSkills;
import utils.TestJvm;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * JF-1515: a coding harness's state path that is a link shows a confined run nothing of the folders JClaw hides, while
 * one linked to a folder of the operator's own, and a workspace beneath a hidden folder, stay as open as before.
 */
class HarnessStateLinkTest extends UnitTest {

    private static final String SECRET = "jf1515-hidden";
    private static final String WORKSPACE_PATH_KEY = "jclaw.workspace.path";

    /** Under the checkout: a Linux run's own {@code /tmp} would hide the files whatever the sandbox does with them. */
    private Path root;
    private Path home;
    private Path data;
    private Path workspace;
    private List<Path> hidden;
    private String savedWorkspaces;

    @BeforeEach
    void setUp() throws Exception {
        ShellSandboxDefaults.reset();
        ConfigService.set(HarnessSandbox.ACP_SANDBOX_KEY, "");
        root = Files.createDirectories(Play.applicationPath.toPath()
                .resolve("tmp/test-harness-state-link/" + TestJvm.number() + "/" + UUID.randomUUID())).toRealPath();
        home = Files.createDirectories(root.resolve("home"));
        data = Files.createDirectories(root.resolve("install/data"));
        workspace = Files.createDirectories(root.resolve("install/workspace/run"));
        hidden = List.of(data);
        savedWorkspaces = Play.configuration.getProperty(WORKSPACE_PATH_KEY);
        workspacesIn(workspace.getParent());
        Files.writeString(Files.createDirectories(data.resolve("vault")).resolve("key.txt"), SECRET + "\n");
        Files.writeString(data.resolve("key.txt"), SECRET + "\n");
    }

    @AfterEach
    void tearDown() throws Exception {
        Play.configuration.setProperty(WORKSPACE_PATH_KEY, savedWorkspaces);
        ConfigService.set(HarnessSandbox.ACP_SANDBOX_KEY, "");
        ConfigService.delete(HarnessSandbox.HOME_READS_KEY);
        ShellSandboxDefaults.reset();
        removeAll(root);
    }

    /** Of the checkout, JClaw's own folder here, a confined run works only in what the workspaces folder holds (JF-1574). */
    private static void workspacesIn(Path folder) {
        Play.configuration.setProperty(WORKSPACE_PATH_KEY, folder.toString());
    }

    private static void removeAll(Path folder) throws IOException {
        try (var files = Files.walk(folder)) {
            for (var p : files.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
        }
    }

    private static List<String> shell(String script) {
        return List.of("/bin/sh", "-c", script);
    }

    /** {@code script}'s output, confined as a coding run is here, with the home and hidden folders given. */
    private String confined(Path writeRoot, List<String> allowances, Path home, List<Path> hidden, String script)
            throws Exception {
        var ready = HarnessSandbox.availability();
        assumeTrue(ready.available(), "no sandbox on this host: " + ready.reason());
        if (!OS.MAC.isCurrentOs()) {
            return run(HarnessSandbox.inOwnUserNamespace(HarnessSandbox.linuxArgv(shell(script), writeRoot.toFile(),
                    allowances, home.toString(), hidden, false, HarnessSandbox.runsAsRoot(), List.of(),
                    HarnessSandbox.LinuxPids.OWN_UNDER_OUTER_PROC)), writeRoot);
        }
        var argv = new ArrayList<>(List.of("sandbox-exec", "-p",
                HarnessSandbox.macosProfile(writeRoot.toFile(), allowances, home.toString(), hidden, false)));
        argv.addAll(shell(script));
        return run(argv, writeRoot);
    }

    private static String run(List<String> argv, Path cwd) throws Exception {
        return run(argv, cwd, System.getenv());
    }

    private static String run(List<String> argv, Path cwd, Map<String, String> environment) throws Exception {
        var builder = new ProcessBuilder(argv).directory(cwd.toFile()).redirectErrorStream(true);
        builder.environment().clear();
        builder.environment().putAll(environment);
        var process = builder.start();
        var out = new String(process.getInputStream().readAllBytes());
        assertTrue(process.waitFor(Duration.ofSeconds(30)), "the run finished");
        return out;
    }

    private static String read(Path file) {
        return "cat '" + file + "' 2>/dev/null || echo NOT-READ\n";
    }

    private static String write(Path file) {
        return "{ echo written > '" + file + "'; } 2>/dev/null && echo WROTE || echo NOT-WRITTEN\n";
    }

    /** A state path of each kind that leads into {@link #data}: a folder, a file, the whole of it, and one below a link. */
    private List<Path> statesLinkedIntoData() throws Exception {
        Files.writeString(Files.createDirectories(data.resolve("pi")).resolve("key.txt"), SECRET + "\n");
        return List.of(Files.createSymbolicLink(home.resolve(".claude"), data.resolve("vault")),
                Files.createSymbolicLink(home.resolve(".claude.json"), data.resolve("key.txt")),
                Files.createSymbolicLink(home.resolve(".pi"), data),
                Files.createSymbolicLink(home.resolve(".config"), data).resolve("pi"));
    }

    private String declared(Path state) {
        return home.relativize(state).toString();
    }

    @Test
    @EnabledOnOs({OS.MAC, OS.LINUX})
    void aRunReadsAndWritesNothingInAHiddenFolderItsHarnessesStateIsLinkedTo() throws Exception {
        for (var state : statesLinkedIntoData()) {
            var linked = Files.isDirectory(state) ? state.resolve("key.txt") : state;
            var target = linked.toRealPath();
            assertEquals(SECRET + "\n", run(shell(read(linked)), workspace), "unconfined, the link is followed");

            // On Linux the run may write to the empty folder it sees there, so what the write did is asked of the file.
            assertEquals("NOT-READ\nNOT-READ\n", confined(workspace, List.of(declared(state)), home, hidden,
                    read(target) + read(linked) + "{ echo written > '" + target + "'; } 2>/dev/null; true"), state.toString());
            assertEquals(SECRET + "\n", Files.readString(target), "the hidden file is as it was");
        }
    }

    /** The same on both platforms from the text each sandbox starts with, so it is measured wherever the suite runs. */
    @Test
    void aStatePathLinkedIntoAHiddenFolderAddsNothingToEitherSandbox() throws Exception {
        for (var state : statesLinkedIntoData()) {
            assertEquals(linuxArgv(List.of()), linuxArgv(List.of(declared(state))), state.toString());
            assertEquals(macProfile(List.of()), macProfile(List.of(declared(state))), state.toString());
            assertEquals(linuxArgv(List.of()), linuxArgv(List.of(state.toString())), "given as an absolute path");
        }
    }

    private List<String> linuxArgv(List<String> allowances) {
        return HarnessSandbox.linuxArgv(List.of("true"), workspace.toFile(), allowances, home.toString(), hidden, false, false);
    }

    private String macProfile(List<String> allowances) {
        return HarnessSandbox.macosProfile(workspace.toFile(), allowances, home.toString(), hidden, false);
    }

    @Test
    @EnabledOnOs({OS.MAC, OS.LINUX})
    void aRunReadsNoneOfTheHomeFoldersSecretsItsHarnessesStateIsLinkedTo() throws Exception {
        var key = Files.writeString(Files.createDirectories(home.resolve(".ssh")).resolve("id_test"), SECRET + "\n");
        var folder = Files.createSymbolicLink(home.resolve(".claude"), key.getParent());
        var file = Files.createSymbolicLink(home.resolve(".claude.json"), key);

        for (var state : List.of(folder, file)) {
            assertEquals("NOT-READ\n", confined(workspace, List.of(declared(state)), home, hidden, read(key)), state.toString());
            assertEquals(linuxArgv(List.of()), linuxArgv(List.of(declared(state))), "not bound on Linux");
        }
    }

    @Test
    void aStatePathLinkedToASecretOfAHomeFolderInTheWriteRootAddsNothingToEitherSandbox() throws Exception {
        var below = Files.createDirectories(data.resolve("coding/run"));
        var inside = Files.createDirectories(below.resolve("home"));
        Files.createSymbolicLink(inside.resolve(".claude"), Files.createDirectories(inside.resolve(".ssh")));

        assertEquals(HarnessSandbox.linuxArgv(List.of("true"), below.toFile(), List.of(), inside.toString(), hidden, false, false),
                HarnessSandbox.linuxArgv(List.of("true"), below.toFile(), List.of(".claude"), inside.toString(), hidden, false, false));
        assertEquals(HarnessSandbox.macosProfile(below.toFile(), List.of(), inside.toString(), hidden, false),
                HarnessSandbox.macosProfile(below.toFile(), List.of(".claude"), inside.toString(), hidden, false));
    }

    @Test
    @EnabledOnOs({OS.MAC, OS.LINUX})
    void aRunReadsStateLinkedToAFolderOfTheOperatorsOwn() throws Exception {
        var own = Files.createDirectories(home.resolve("dotfiles/claude"));
        var settings = Files.writeString(own.resolve("settings.json"), "mine\n");
        var link = Files.createSymbolicLink(home.resolve(".claude"), own);

        assertEquals("mine\n", confined(workspace, List.of(".claude"), home, hidden, read(settings)));
        if (OS.MAC.isCurrentOs()) {
            assertEquals("mine\n", confined(workspace, List.of(".claude"), home, hidden, read(link.resolve("settings.json"))));
        }
        assertTrue(linuxArgv(List.of(".claude")).contains(own.toString()), "bound on Linux");
    }

    @Test
    @EnabledOnOs({OS.MAC, OS.LINUX})
    void aWorkspaceBelowAHiddenFolderStaysOpenBesideAStatePathLinkedIntoIt() throws Exception {
        var below = Files.createDirectories(data.resolve("coding/run"));
        Files.writeString(below.resolve("mine.txt"), "mine\n");
        Files.createSymbolicLink(home.resolve(".claude"), data.resolve("vault"));

        assertEquals("mine\nWROTE\nNOT-READ\n", confined(below, List.of(".claude"), home, hidden,
                read(below.resolve("mine.txt")) + write(below.resolve("new.txt")) + read(data.resolve("vault/key.txt"))));
        assertEquals("written\n", Files.readString(below.resolve("new.txt")));
    }

    /** The home folder is reached through a link too, which is its address and no link of the state path's. */
    @Test
    @EnabledOnOs({OS.MAC, OS.LINUX})
    void inAHomeFolderBelowAHiddenOneTheHarnessesOwnStateIsReadAndWhatALinkThereLeadsToIsNot() throws Exception {
        var below = Files.createDirectories(data.resolve("home"));
        var address = Files.createSymbolicLink(root.resolve("operator"), below);
        var settings = Files.writeString(Files.createDirectories(below.resolve(".claude")).resolve("settings.json"), "mine\n");
        Files.createSymbolicLink(below.resolve(".claude.json"), data.resolve("key.txt"));

        assertEquals("mine\nNOT-READ\n", confined(workspace, List.of(".claude", ".claude.json"), address, hidden,
                read(settings) + read(data.resolve("key.txt"))));
    }

    /**
     * It reads there and no more: were the write rule at the folder the link leads to, a run that swapped its own state
     * folder for a link would choose what the next run writes.
     */
    @Test
    @EnabledOnOs({OS.MAC, OS.LINUX})
    void aStatePathLinkedToAFolderOfTheOperatorsOwnLetsARunWriteNothingThere() throws Exception {
        var own = Files.createDirectories(home.resolve("documents"));
        var file = Files.writeString(own.resolve("a.txt"), "mine\n");
        var link = Files.createSymbolicLink(home.resolve(".claude"), own);

        confined(workspace, List.of(".claude"), home, hidden, write(file) + write(link.resolve("a.txt")));
        assertEquals("mine\n", Files.readString(file));
    }

    /**
     * The path judged is the one the argv and the profile name: the loop ends once the sandbox was built often enough
     * over the file and over the link, so neither state of it goes unmeasured.
     */
    @Test
    void aStatePathSwappedForALinkWhileTheSandboxIsBuiltOpensNothingInAHiddenFolder() throws Exception {
        var state = Files.writeString(home.resolve(".claude.json"), "mine\n");
        var key = data.resolve("key.txt");
        var stop = new AtomicBoolean();
        var swaps = CompletableFuture.runAsync(() -> swapUntil(stop, state, key));
        try {
            for (int opened = 0, left = 0; (opened < 1000 || left < 1000) && !swaps.isDone(); ) {
                var argv = linuxArgv(List.of(".claude.json"));
                assertFalse(argv.contains(key.toString()), "bound on Linux: " + argv);
                assertFalse(macProfile(List.of(".claude.json")).contains(key.toString()), "named in the macOS profile");
                if (argv.contains(state.toString())) opened++;
                else left++;
            }
        } finally {
            stop.set(true);
        }
        swaps.get(30, TimeUnit.SECONDS);
    }

    /** Puts a link to {@code target} and a plain file at {@code state} in turn, each in one step, until {@code stop}. */
    private void swapUntil(AtomicBoolean stop, Path state, Path target) {
        var next = root.resolve("next");
        try {
            while (!stop.get()) {
                Files.move(Files.createSymbolicLink(next, target), state, StandardCopyOption.ATOMIC_MOVE);
                Files.move(Files.writeString(next, "mine\n"), state, StandardCopyOption.ATOMIC_MOVE);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** At the path the link leads to, which the write root's own bind has already opened. */
    @Test
    void theBindOfAnAllowanceThatLeadsIntoTheRunsOwnWriteRootGoesOnTopOfIt() throws Exception {
        var below = Files.createDirectories(data.resolve("coding/run"));
        var own = Files.createDirectories(below.resolve("own/tool"));
        var link = Files.createSymbolicLink(below.resolve("linked"), own.getParent());

        var expected = new ArrayList<>(HarnessSandbox.linuxArgv(List.of("true"), below.toFile(), List.of(),
                home.toString(), hidden, false, false));
        var writable = Collections.indexOfSubList(expected, List.of("--bind", below.toString(), below.toString()));
        assertTrue(writable > 0, expected.toString());
        expected.addAll(writable + 3, List.of("--ro-bind-try", own.toString(), own.toString()));
        assertEquals(expected, HarnessSandbox.linuxArgv(List.of("true"), below.toFile(),
                List.of(link.resolve("tool").toString()), home.toString(), hidden, false, false));
    }

    /** {@code script}'s output as a custom agent's command in {@code agent}, with {@link #home} as the home folder. */
    private String asCustomAgent(Path agent, String script) throws Exception {
        var ready = HarnessSandbox.availability();
        assumeTrue(ready.available(), "no sandbox on this host: " + ready.reason());
        var savedHome = System.getProperty("user.home");
        try {
            System.setProperty("user.home", home.toString());
            var confined = HarnessSandbox.wrapCustomAgentShell(shell(script), agent.toFile(), Map.of("PATH", "/usr/bin:/bin"));
            return run(confined.argv(), agent, confined.env());
        } finally {
            System.setProperty("user.home", savedHome);
        }
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    void anAllowanceThatLeadsIntoTheRunsOwnWriteRootStaysBoundThere() throws Exception {
        var agent = Files.createDirectories(WorkspaceFiles.workspaceRoot().resolve("jf1515-" + UUID.randomUUID())).toRealPath();
        try {
            var skill = Files.writeString(Files.createDirectories(agent.resolve("own").resolve(BuiltInSkills.NAMES.getFirst()))
                    .resolve("SKILL.md"), "shipped\n");
            var link = Files.createSymbolicLink(agent.resolve("skills"), agent.resolve("own"));
            var linked = link.resolve(skill.getParent().getFileName()).resolve("SKILL.md");

            assertEquals("shipped\nNOT-WRITTEN\nNOT-WRITTEN\nWROTE\n", asCustomAgent(agent,
                    read(linked) + write(linked) + write(skill) + write(agent.resolve("mine.txt"))));
            assertEquals("shipped\n", Files.readString(skill));
        } finally {
            removeAll(agent);
        }
    }

    @Test
    @EnabledOnOs({OS.MAC, OS.LINUX})
    void aCustomAgentReadsAFolderListedForItButNothingInAHiddenFolderOneIsLinkedTo() throws Exception {
        var logs = Files.createDirectories(application("logs").resolve("jf1515-" + UUID.randomUUID()));
        try {
            var key = Files.writeString(logs.resolve("key.txt"), SECRET + "\n");
            var link = Files.createSymbolicLink(home.resolve("linked"), logs);
            var tools = Files.writeString(Files.createDirectories(home.resolve("tools")).resolve("a.txt"), "mine\n");
            ConfigService.set(HarnessSandbox.HOME_READS_KEY, link + "," + tools.getParent());

            assertEquals("mine\nNOT-READ\nNOT-READ\n", asCustomAgent(workspace,
                    read(tools) + read(key) + read(link.resolve("key.txt"))));
        } finally {
            removeAll(logs);
        }
    }

    /**
     * A program in a read-only allowance needs no lock of its own, whether a link led there or not, and one in an
     * allowance the run is not given keeps its lock: here a home secret in the folder the run writes.
     */
    @Test
    void onLinuxAProgramGoesWithoutItsLockOnlyWhereAnAllowanceIsBoundReadOnlyOverIt() throws Exception {
        var below = Files.createDirectories(data.resolve("coding/run"));
        var server = Files.createDirectories(below.resolve("server"));
        var linked = Files.createSymbolicLink(home.resolve(".claude"), server);
        var none = new HarnessSandbox.ProgramLock(List.of(), List.of(), false);
        for (var allowance : List.of(server, linked)) {
            assertEquals(none, HarnessSandbox.confinedLinuxLock(lockOn(server), below.toFile(), List.of(allowance.toString()),
                    home.toString(), hidden), allowance.toString());
            var argv = HarnessSandbox.linuxArgv(List.of("true"), below.toFile(), List.of(allowance.toString()),
                    home.toString(), hidden, false, false);
            assertTrue(Collections.indexOfSubList(argv, List.of("--ro-bind-try", server.toString(), server.toString())) > 0,
                    argv.toString());
        }

        var secret = Files.createDirectories(home.resolve(".ssh"));
        var unbound = Files.createSymbolicLink(home.resolve(".pi"), secret);
        assertEquals(lockOn(secret), HarnessSandbox.confinedLinuxLock(lockOn(secret), home.toFile(),
                List.of(unbound.toString()), home.toString(), hidden));
    }

    private static HarnessSandbox.ProgramLock lockOn(Path folder) {
        return new HarnessSandbox.ProgramLock(List.of(new HarnessSandbox.LockedPath(folder.resolve("start.sh"),
                HarnessSandbox.LockedPath.Shape.PRESENT)), List.of(folder), false);
    }

    private static String refusal(Path state, Path folder) {
        return "sandbox: " + state + ", where the coding harness keeps its state, leads through a link into " + folder
                + ", which a confined run may not read. Make it a real file or folder, and start the run again";
    }

    private static Path application(String name) throws Exception {
        return Play.applicationPath.toPath().toRealPath().resolve(name);
    }

    @Test
    @EnabledOnOs({OS.MAC, OS.LINUX})
    void aConfinedRunWhoseHarnessKeepsItsStateBehindALinkIntoAHiddenFolderIsRefusedSayingWhatToChange() throws Exception {
        ConfigService.set(HarnessSandbox.ACP_SANDBOX_KEY, "true");
        assumeTrue(HarnessSandbox.availability().available(), HarnessSandbox.availability().reason());
        var conf = application("conf");
        var folder = Files.createSymbolicLink(home.resolve(".claude"), conf);
        var file = Files.createSymbolicLink(home.resolve(".claude.json"), conf.resolve("application.conf"));

        for (var state : List.of(folder, file)) {
            var refused = assertThrows(HarnessSandbox.SandboxUnavailableException.class,
                    () -> CodingRunProbe.confined(workspace, List.of(state.toString()), "true"));
            assertEquals(refusal(state, conf), refused.getMessage());
        }
        ConfigService.set(HarnessSandbox.ACP_SANDBOX_KEY, "");
        assertEquals(List.of("true"), HarnessSandbox.wrap(List.of("true"), workspace.toFile(), List.of(folder.toString()),
                HarnessSandbox.ACP_SANDBOX_KEY, true), "a run the key leaves alone is shown no state path");
    }

    /** JClaw's own {@code .git} and {@code .claude}, which only a confined run is refused. */
    @Test
    @EnabledOnOs({OS.MAC, OS.LINUX})
    void aConfinedRunWhoseHarnessKeepsItsStateBehindALinkIntoJclawsRepositoryIsRefused() throws Exception {
        ConfigService.set(HarnessSandbox.ACP_SANDBOX_KEY, "true");
        assumeTrue(HarnessSandbox.availability().available(), HarnessSandbox.availability().reason());
        for (var name : List.of(".git", ".claude")) {
            var folder = application(name);
            assertTrue(Files.exists(folder), "the suite runs in a checkout, which has a " + name);
            var state = Files.createSymbolicLink(home.resolve("state" + name), folder);
            var refused = assertThrows(HarnessSandbox.SandboxUnavailableException.class,
                    () -> CodingRunProbe.confined(workspace, List.of(state.toString()), "true"));
            assertEquals(refusal(state, folder), refused.getMessage());
        }
    }

    @Test
    @EnabledOnOs({OS.MAC, OS.LINUX})
    void aConfinedRunWhoseHarnessKeepsItsStateInItsOwnFolderBelowAHiddenOneStarts() throws Exception {
        ConfigService.set(HarnessSandbox.ACP_SANDBOX_KEY, "true");
        assumeTrue(HarnessSandbox.availability().available(), HarnessSandbox.availability().reason());
        var below = Files.createDirectories(application("logs").resolve("jf1515-" + UUID.randomUUID() + "/run"));
        workspacesIn(below.getParent());
        try {
            var settings = Files.writeString(Files.createDirectories(below.resolve("state")).resolve("settings.json"), "mine\n");
            var link = Files.createSymbolicLink(home.resolve(".claude"), settings.getParent());

            assertEquals(new CodingRunProbe.Outcome(0, "mine\n"),
                    CodingRunProbe.confined(below, List.of(link.toString()), "cat '" + settings + "'"));
        } finally {
            removeAll(below.getParent());
        }
    }

    @Test
    @EnabledOnOs({OS.MAC, OS.LINUX})
    void aConfinedRunWhoseHarnessKeepsItsStateBehindALinkToAFolderOfTheOperatorsOwnStarts() throws Exception {
        ConfigService.set(HarnessSandbox.ACP_SANDBOX_KEY, "true");
        assumeTrue(HarnessSandbox.availability().available(), HarnessSandbox.availability().reason());
        var own = Files.createDirectories(home.resolve("dotfiles/claude"));
        var settings = Files.writeString(own.resolve("settings.json"), "mine\n");
        var link = Files.createSymbolicLink(home.resolve(".claude"), own);

        assertEquals(new CodingRunProbe.Outcome(0, "mine\n"),
                CodingRunProbe.confined(workspace, List.of(link.toString()), "cat '" + settings + "'"));
    }

    private static String folderRefusal(Path folder, Path hidden) {
        return "sandbox: " + folder + ", the folder the coding run would work in, leads through a link into " + hidden
                + ", which a confined run may not read. Replace the link with a real folder, and start the run again";
    }

    /** Judged before any sandbox is looked for, so it is measured wherever the suite runs. */
    @Test
    void aConfinedRunWhoseFolderLeadsThroughALinkIntoAHiddenFolderIsRefused() throws Exception {
        ConfigService.set(HarnessSandbox.ACP_SANDBOX_KEY, "true");
        var logs = application("logs");
        var behind = Files.createDirectories(logs.resolve("jf1528-" + UUID.randomUUID() + "/run"));
        try {
            var own = Files.createSymbolicLink(home.resolve("own"), behind);
            var parent = Files.createSymbolicLink(home.resolve("coding"), behind.getParent());
            for (var folder : List.of(own, parent.resolve("run"), parent.resolve("not-made-yet"))) {
                var refused = assertThrows(HarnessSandbox.SandboxUnavailableException.class,
                        () -> HarnessSandbox.wrap(List.of("true"), folder.toFile(), List.of(), HarnessSandbox.ACP_SANDBOX_KEY, true));
                assertEquals(folderRefusal(folder, logs), refused.getMessage());
            }
        } finally {
            removeAll(behind.getParent());
        }
    }

    @Test
    void aConfinedRunWhoseFolderIsALinkToJClawsOwnRepositoryFoldersIsRefused() throws Exception {
        ConfigService.set(HarnessSandbox.ACP_SANDBOX_KEY, "true");
        for (var name : List.of(".git", ".claude")) {
            var folder = Files.createSymbolicLink(home.resolve("to" + name), application(name));
            var refused = assertThrows(HarnessSandbox.SandboxUnavailableException.class,
                    () -> HarnessSandbox.wrap(List.of("true"), folder.toFile(), List.of(), HarnessSandbox.ACP_SANDBOX_KEY, true));
            assertEquals(folderRefusal(folder, application(name)), refused.getMessage());
        }
    }

    /** macOS opens a file by its name in another letter case; a part not made yet keeps the case it is given. */
    @Test
    @EnabledOnOs(OS.MAC)
    void aFolderNotMadeYetAndAStateBelowAHiddenFolderNamedInAnotherLetterCaseAreOpened() throws Exception {
        ConfigService.set(HarnessSandbox.ACP_SANDBOX_KEY, "true");
        var made = Files.createDirectories(application("logs").resolve("jf1528-" + UUID.randomUUID() + "/state")).getParent();
        try {
            var otherCase = application("LOGS").resolve(made.getFileName());
            assumeTrue(Files.exists(otherCase), "this volume tells letter cases apart");
            workspacesIn(made);
            var argv = HarnessSandbox.wrap(List.of("true"), otherCase.resolve("Not-Made-Yet").toFile(),
                    List.of(otherCase.resolve("STATE").toString()), HarnessSandbox.ACP_SANDBOX_KEY, true).toString();
            for (var opened : List.of("Not-Made-Yet", "state")) {
                var rule = "(allow file-read* file-write* (subpath \"" + made.resolve(opened) + "\"))";
                assertTrue(argv.contains(rule), "no " + rule + " in " + argv);
            }
        } finally {
            removeAll(made);
        }
    }

    /** The folder is resolved once, so the argv and the profile open the very path that was judged. */
    @Test
    @EnabledOnOs({OS.MAC, OS.LINUX})
    void theFolderAConfinedRunOpensIsTheOneThatWasJudged() throws Exception {
        ConfigService.set(HarnessSandbox.ACP_SANDBOX_KEY, "true");
        assumeTrue(HarnessSandbox.availability().available(), HarnessSandbox.availability().reason());
        var behind = Files.createDirectories(application("logs").resolve("jf1528-" + UUID.randomUUID() + "/run"));
        // A folder the check lets through.
        var ordinary = Files.createDirectories(workspace.resolve("ordinary/run"));
        var coding = Files.createSymbolicLink(workspace.resolve("coding"), ordinary.getParent());
        var stop = new AtomicBoolean();
        var swaps = CompletableFuture.runAsync(() -> relinkUntil(stop, coding, behind.getParent(), ordinary.getParent()));
        try {
            int started = 0;
            int refused = 0;
            for (int i = 0; i < 5_000 && (started < 20 || refused < 20); i++) {
                try {
                    var argv = HarnessSandbox.wrap(List.of("true"), coding.resolve("run").toFile(), List.of(),
                            HarnessSandbox.ACP_SANDBOX_KEY, true);
                    assertFalse(argv.toString().contains(behind.toString()), "opened: " + argv);
                    started++;
                } catch (HarnessSandbox.SandboxUnavailableException _) {
                    refused++;
                }
            }
            assertTrue(started > 0 && refused > 0, "started " + started + ", refused " + refused);
        } finally {
            stop.set(true);
            swaps.handle((_, _) -> null).get(30, TimeUnit.SECONDS);
            removeAll(behind.getParent());
        }
        swaps.get();
    }

    /** Points {@code link} at each of {@code targets} in turn, each in one step, until {@code stop}. */
    private void relinkUntil(AtomicBoolean stop, Path link, Path... targets) {
        try {
            while (!stop.get()) {
                for (var target : targets) {
                    Files.move(Files.createSymbolicLink(root.resolve("next"), target), link, StandardCopyOption.ATOMIC_MOVE);
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** An approved edit hides folders of its own, the agents' workspaces among them, and is refused for a link into any. */
    @Test
    @EnabledOnOs({OS.MAC, OS.LINUX})
    void anApprovedEditWhoseHarnessKeepsItsStateBehindALinkIntoAFolderItsFenceHidesIsRefused() throws Exception {
        assumeTrue(HarnessSandbox.availability().available(), HarnessSandbox.availability().reason());
        var fence = HarnessSandbox.JclawEditFence.strict();
        var workspaces = Files.createDirectories(WorkspaceFiles.workspaceRoot()).toRealPath();
        for (var folder : List.of(workspaces, Files.createDirectories(application("logs")))) {
            var state = Files.createSymbolicLink(home.resolve(".claude-" + folder.getFileName()), folder);
            var refused = assertThrows(HarnessSandbox.SandboxUnavailableException.class,
                    () -> HarnessSandbox.wrapJclawEdit(List.of("true"), fence, List.of(state.toString())));
            assertEquals(refusal(state, folder), refused.getMessage());
        }

        var edited = new HarnessSandbox.JclawEditFence(workspace, List.of(), hidden);
        for (var state : statesLinkedIntoData()) {
            var refused = assertThrows(HarnessSandbox.SandboxUnavailableException.class,
                    () -> HarnessSandbox.wrapJclawEdit(List.of("true"), edited, List.of(state.toString())));
            assertEquals(refusal(state, data), refused.getMessage());
        }
    }
}
