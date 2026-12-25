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
import utils.TestJvm;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * JF-1515: a coding harness's state path that is a link shows a confined run nothing of the folders JClaw hides, while
 * one linked to a folder of the operator's own, and a workspace beneath a hidden folder, stay as open as before.
 */
class HarnessStateLinkTest extends UnitTest {

    private static final String SECRET = "jf1515-hidden";

    /** Under the checkout: a Linux run's own {@code /tmp} would hide the files whatever the sandbox does with them. */
    private Path root;
    private Path home;
    private Path data;
    private Path workspace;
    private List<Path> hidden;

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
        Files.writeString(Files.createDirectories(data.resolve("vault")).resolve("key.txt"), SECRET + "\n");
        Files.writeString(data.resolve("key.txt"), SECRET + "\n");
    }

    @AfterEach
    void tearDown() throws Exception {
        ConfigService.set(HarnessSandbox.ACP_SANDBOX_KEY, "");
        ShellSandboxDefaults.reset();
        try (var files = Files.walk(root)) {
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
        var process = new ProcessBuilder(argv).directory(cwd.toFile()).redirectErrorStream(true).start();
        var out = new String(process.getInputStream().readAllBytes());
        assertTrue(process.waitFor(30, TimeUnit.SECONDS), "the run finished");
        return out;
    }

    private static String read(Path file) {
        return "cat '%s' 2>/dev/null || echo NOT-READ\n".formatted(file);
    }

    private static String write(Path file) {
        return "{ echo written > '%s'; } 2>/dev/null && echo WROTE || echo NOT-WRITTEN\n".formatted(file);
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

    /** At its real path on both platforms; the home folder a Linux run gets is empty, so the link itself is not in it. */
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

    /** A path in a read-only allowance needs no lock of its own, and one the run is not shown is no such allowance. */
    @Test
    void onLinuxAProgramStaysLockedWhereAnAllowanceThatIsNotBoundLeadsToIt() throws Exception {
        var below = Files.createDirectories(data.resolve("coding/run"));
        var server = Files.writeString(Files.createDirectories(below.resolve("server")).resolve("start.sh"), "true\n");
        var link = Files.createSymbolicLink(home.resolve(".claude"), server.getParent());
        var lock = new HarnessSandbox.ProgramLock(
                List.of(new HarnessSandbox.LockedPath(server, HarnessSandbox.LockedPath.Shape.PRESENT)),
                List.of(server.getParent()), false);

        assertEquals(lock, HarnessSandbox.confinedLinuxLock(lock, below.toFile(), List.of(declared(link)), home.toString(),
                hidden));
        assertEquals(new HarnessSandbox.ProgramLock(List.of(), List.of(), false), HarnessSandbox.confinedLinuxLock(lock,
                below.toFile(), List.of(server.getParent().toString()), home.toString(), hidden), "bound read-only");
    }

    private static String refusal(Path state, Path folder) {
        return "sandbox: " + state + ", where the coding harness keeps its state, leads through a link into " + folder
                + ", which a confined run may not read. Make it a real file or folder, or link it to one elsewhere, and"
                + " start the run again";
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
