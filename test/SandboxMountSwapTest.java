import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import play.Play;
import play.test.UnitTest;
import services.WorkspaceFiles;
import tools.HarnessSandbox;
import tools.HarnessSandbox.JclawEditFence;
import tools.HarnessSandbox.LinuxPids;
import tools.HarnessSandbox.LockedPath;
import tools.HarnessSandbox.LockedPath.Shape;
import tools.HarnessSandbox.MainFence;
import tools.HarnessSandbox.ProgramLock;
import tools.LockedMountCheck;
import utils.BuiltInSkills;
import utils.SandboxHiddenRoots;
import utils.SubprocessEnv;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * JF-1491: a Linux command whose sandbox came out with other mounts than JClaw asked for does not start, whether or not
 * an MCP server is loosened. bwrap looks each folder up by name after JClaw built its arguments, so each test builds
 * them, swaps a folder for a link, and only then starts bwrap; a source swapped alone, which no test can time, is a bind
 * given the source the swap would have left it. {@code LockedMountCheckTest} pins what the check makes of a mount table.
 */
class SandboxMountSwapTest extends UnitTest {

    private static final String REFUSED = LockedMountCheck.REFUSAL + "\nexit 126";

    /** Changes a file in the folder it is given, or says that it may not. */
    private static final String WRITES_KEPT = "echo started; { echo changed > %s/notes.txt; } 2>/dev/null || echo read-only";

    /** Prints the files it is given, or says that it could not read every one. */
    private static final String READS = "echo started; cat %s 2>/dev/null || echo unread";

    private static final String READ_NOTHING = "started\nunread\nexit 0";

    private Path root;
    private Path workspace;
    private Path skills;
    /** Read-only to every confined run here: outside its write root, and in no hidden folder. */
    private Path kept;

    @BeforeEach
    void setUp() throws IOException {
        // Not under /tmp or the home folder, which a confined run has empty ones of.
        root = SandboxHiddenRoots.canonical(Path.of("/var/tmp")).resolve("jf1491-" + UUID.randomUUID());
        workspace = Files.createDirectories(root.resolve("above/ws"));
        skills = workspace.resolve("skills");
        Files.writeString(Files.createDirectories(skills.resolve("skill-creator")).resolve("SKILL.md"), "built in\n");
        kept = Files.createDirectories(root.resolve("kept"));
        Files.writeString(kept.resolve("notes.txt"), "kept\n");
        // bwrap refuses, for a reason of its own, a bind of a name the swapped-in folder does not hold.
        for (var folder : List.of(kept, kept.resolve("ws"))) {
            Files.writeString(Files.createDirectories(folder.resolve("srv")).resolve("server.sh"), "#!/bin/sh\n");
        }
    }

    @AfterEach
    void tearDown() throws IOException {
        remove(root);
    }

    // ===== which commands the check goes ahead of, on any host =====

    /** A custom agent's command, a coding run, one that edits JClaw and a script, no program of a server's locked. */
    @Test
    void everyConfinedLinuxCommandStartsBehindTheCheck() {
        var command = List.of("/usr/bin/true", "a b");
        for (var pids : List.of(LinuxPids.OWN, LinuxPids.OWN_UNDER_OUTER_PROC)) {
            assertBehindTheCheck(command, HarnessSandbox.customAgentLinuxArgv(command, workspace.toFile(), List.of(), "/home/op",
                    new HarnessSandbox.LinuxLimits(List.of(), false, false, List.of(), pids, ProgramLock.NONE)));
            assertBehindTheCheck(command, HarnessSandbox.linuxArgv(command, workspace.toFile(), List.of(".claude"),
                    HarnessSandbox.ACP_SANDBOX_KEY, List.of(), pids));
            assertBehindTheCheck(command, HarnessSandbox.jclawEditLinuxArgv(command, new JclawEditFence(workspace,
                    List.of(skills), List.of(), List.of()), List.of(".claude"), "/home/op", false, List.of(), pids));
            assertBehindTheCheck(command, HarnessSandbox.scriptLinuxArgv(command, workspace, kept, "/home/op", List.of(), false,
                    List.of(), pids));
        }
    }

    /**
     * The Main Agent's fence leaves every folder but JClaw's own as it is, so its mounts can come out otherwise only where
     * it binds a folder above a display's cookie, or what a server's lock holds.
     */
    @Test
    void theMainAgentsFenceChecksItsMountsWhereItBindsAFolderAboveACookie() {
        var command = List.of("/usr/bin/true", "a b");
        var fence = new MainFence(List.of(Path.of("/srv/jclaw")), Path.of("/srv/jclaw/workspace"),
                List.of(Path.of("/srv/jclaw/data")), List.of(), 4242);
        var cookie = List.of(root.resolve("session/Xauthority"));

        assertBehindTheCheck(command, HarnessSandbox.mainFenceLinuxArgv(command, fence, null, false, List.of(), cookie,
                List.of(root.resolve("session"))));
        var program = root.resolve("srv/server.sh");
        assertBehindTheCheck(command, HarnessSandbox.mainFenceLinuxArgv(command, fence.withPrograms(new ProgramLock(
                List.of(new LockedPath(program, Shape.PRESENT)), List.of(), false)), null, false, List.of(), cookie, List.of()));
        for (var programs : List.of(ProgramLock.NONE,
                new ProgramLock(List.of(new LockedPath(program, Shape.LINK)), List.of(), true))) {
            assertFalse(HarnessSandbox.mainFenceLinuxArgv(command, fence.withPrograms(programs), null, false, List.of(),
                    cookie, List.of()).contains(LockedMountCheck.MOUNTS), "with neither it starts as before");
        }
    }

    private static void assertBehindTheCheck(List<String> command, List<String> argv) {
        assertEquals(1, Collections.frequency(argv, LockedMountCheck.MOUNTS), "the check goes ahead once: " + argv);
        assertEquals(command, argv.subList(argv.size() - command.size(), argv.size()));
    }

    // ===== a folder swapped before the command starts, on Linux =====

    /** The skills folder, the workspace and a folder above it, each a link into the read-only folder by the start. */
    @Test
    @EnabledOnOs(OS.LINUX)
    void aCustomAgentsCommandDoesNotStartOnceAFolderItsSandboxBindsLeadsToAReadOnlyOne() throws Exception {
        assumeWorkingSandbox();
        for (var programs : List.of(ProgramLock.NONE, lockInTheWorkspace())) {
            for (var folder : List.of(skills, workspace, workspace.getParent())) {
                var start = customAgents(WRITES_KEPT.formatted(kept), programs);
                assertEquals("started\nread-only\nexit 0", outputOf(start), "with nothing swapped it runs");

                var out = withLinkInPlaceOf(folder, kept, () -> outputOf(start));

                assertEquals("kept\n", Files.readString(kept.resolve("notes.txt")), folder + " led to a read-only file");
                assertNotStarted(out, folder + " swapped, the lock " + programs.locked());
            }
        }
    }

    /**
     * The skills folder a link to a folder the sandbox emptied before, or to one that holds it: bound over itself, that
     * folder would show again what the sandbox hides, and writable.
     */
    @Test
    @EnabledOnOs(OS.LINUX)
    void aCustomAgentsCommandDoesNotStartOnceItsSkillsFolderLeadsToAHiddenOne() throws Exception {
        assumeWorkingSandbox();
        inAHomeFolderOfItsOwn((script, target) -> {
            for (var programs : List.of(ProgramLock.NONE, lockInTheWorkspace())) {
                var start = customAgents(script, programs);
                assertEquals(READ_NOTHING, outputOf(start), "with nothing swapped it reads nothing");
                assertNotStarted(withLinkInPlaceOf(skills, target, () -> outputOf(start)),
                        "a link to " + target + ", the lock " + programs.locked());
            }
        });
    }

    /**
     * A built-in skill's folder, bound read-only, a link to a folder the sandbox emptied before, or to one that holds it:
     * bound over itself, that folder would show again what the sandbox hides, as read-only as it was asked to be.
     */
    @Test
    @EnabledOnOs(OS.LINUX)
    void aCustomAgentsCommandDoesNotStartOnceABuiltInSkillsFolderLeadsAboveAHiddenOne() throws Exception {
        assumeWorkingSandbox();
        inAHomeFolderOfItsOwn((script, target) -> {
            for (var programs : List.of(ProgramLock.NONE, lockInTheWorkspace())) {
                var start = customAgents(script, programs);
                assertEquals(READ_NOTHING, outputOf(start), "with nothing swapped it reads nothing");
                assertNotStarted(withLinkInPlaceOf(skills.resolve("skill-creator"), target, () -> outputOf(start)),
                        "a link to " + target + ", the lock " + programs.locked());
            }
        });
    }

    /** One missing when the arguments are built, and a link there by the start, is given to no command. */
    @Test
    @EnabledOnOs(OS.LINUX)
    void aCustomAgentsCommandReadsNothingThroughALinkMadeAtAMissingBuiltInSkillsName() throws Exception {
        assumeWorkingSandbox();
        inAHomeFolderOfItsOwn((script, target) -> {
            var start = customAgents(script, ProgramLock.NONE);
            var link = Files.createSymbolicLink(skills.resolve("jclaw-api"), skills.relativize(target));
            try {
                assertEquals(READ_NOTHING, outputOf(start), "a link to " + target);
            } finally {
                Files.delete(link);
            }
        });
    }

    /** Nor through one that stood there before: a link is never followed to what it names. */
    @Test
    @EnabledOnOs(OS.LINUX)
    void aCustomAgentsCommandReadsNothingThroughALinkThatStoodAtABuiltInSkillsName() throws Exception {
        assumeWorkingSandbox();
        inAHomeFolderOfItsOwn((script, target) -> {
            for (var name : BuiltInSkills.NAMES) {
                var folder = Files.createDirectories(skills.resolve(name));
                assertEquals(READ_NOTHING, withLinkInPlaceOf(folder, target,
                        () -> outputOf(customAgents(script, ProgramLock.NONE))), name + ", a link to " + target);
            }
        });
    }

    /** A file an approved edit of JClaw keeps read-only, a link to the folder above the home folder by the start. */
    @Test
    @EnabledOnOs(OS.LINUX)
    void anEditOfJclawDoesNotStartOnceAFileItKeepsLeadsAboveTheHomeFolder() throws Exception {
        assumeWorkingSandbox();
        var home = Files.createDirectories(root.resolve("homes/op"));
        Files.writeString(home.resolve("notes.txt"), "of the home folder\n");
        var guard = Files.writeString(Files.createDirectories(workspace.resolve("bin")).resolve("guard"), "guard\n");
        var start = processOf(HarnessSandbox.jclawEditLinuxArgv(List.of("/bin/sh", "-c", READS.formatted(home.resolve("notes.txt"))),
                new JclawEditFence(workspace, List.of(guard), List.of(), List.of()), List.of(), home.toString(),
                HarnessSandbox.runsAsRoot(), List.of(), LinuxPids.OWN_UNDER_OUTER_PROC), SubprocessEnv.filteredHostEnv());

        assertEquals(READ_NOTHING, outputOf(start), "with nothing swapped it reads nothing");
        assertNotStarted(withLinkInPlaceOf(guard, home.getParent(), () -> outputOf(start)), "the file swapped");
    }

    /** The skills folder a link only while bwrap looked up what to bind there, and itself again when bwrap bound it. */
    @Test
    @EnabledOnOs(OS.LINUX)
    void aCustomAgentsCommandDoesNotStartOnceAHiddenFolderStandsAtItsSkillsFolder() throws Exception {
        assumeWorkingSandbox();
        var secret = secretInAHiddenFolder();
        try {
            for (var programs : List.of(ProgramLock.NONE, lockInTheWorkspace())) {
                var start = customAgents(READS.formatted(skills.resolve(secret.getFileName())), programs);
                bindFrom(secret.getParent(), skills, start);
                assertEquals(REFUSED, outputOf(start));
            }
        } finally {
            Files.delete(secret);
        }
    }

    /**
     * The host's process list, its shared memory and its terminals, each at a path where the sandbox has one of its own:
     * what stands there leads where the host's path does, so only its not being the sandbox's tells.
     */
    @Test
    @EnabledOnOs(OS.LINUX)
    void aCustomAgentsCommandDoesNotStartOnceItsSkillsFolderLeadsToAFileSystemTheSandboxHasItsOwnOf() throws Exception {
        assumeWorkingSandbox();
        for (var programs : List.of(ProgramLock.NONE, lockInTheWorkspace())) {
            for (var ofHost : List.of("/proc", "/dev", "/dev/shm", "/dev/pts")) {
                var start = customAgents("echo started", programs);
                if (ofHost.equals("/proc") && !start.command().contains("--proc")) continue;
                assertEquals("started\nexit 0", outputOf(start), "with nothing swapped it runs");
                assertNotStarted(withLinkInPlaceOf(skills, Path.of(ofHost), () -> outputOf(start)), ofHost);
            }
        }
    }

    /** {@code /proc} above, on a host where bwrap mounts one of the sandbox's own; a container mostly has none. */
    @Test
    @EnabledOnOs(OS.LINUX)
    void aCustomAgentsCommandSeesNoProcessOfTheHosts() throws Exception {
        assumeWorkingSandbox();
        var start = customAgents("echo started; ls -d /proc/" + ProcessHandle.current().pid() + " 2>/dev/null || echo unseen",
                ProgramLock.NONE);
        assumeTrue(start.command().contains("--proc"), "this host lets bwrap mount no process list");
        assertEquals("started\nunseen\nexit 0", outputOf(start), "with nothing swapped it runs");
        assertNotStarted(withLinkInPlaceOf(skills, Path.of("/proc"), () -> outputOf(start)), "/proc");
    }

    /** The folder of a coding run's harness, bound read-only out of an empty home, a link to one the run was never given. */
    @Test
    @EnabledOnOs(OS.LINUX)
    void aCodingRunDoesNotStartOnceItsHarnessesStateLeadsElsewhere() throws Exception {
        assumeWorkingSandbox();
        var home = root.resolve("home/op");
        var state = Files.createDirectories(home.resolve(".harness"));
        Files.writeString(state.resolve("notes.txt"), "state\n");
        var other = Files.createDirectories(home.resolve("other"));
        Files.writeString(other.resolve("notes.txt"), "other\n");
        var script = "cat " + state.resolve("notes.txt");

        assertEquals("state\nexit 0", outputOf(codingRun(home, script)), "with nothing swapped it runs");
        var start = codingRun(home, script);
        assertEquals(REFUSED, withLinkInPlaceOf(state, other, () -> outputOf(start)));
    }

    /** A coding run's own folder, and the folder above it, a link to a folder that is read-only to it. */
    @Test
    @EnabledOnOs(OS.LINUX)
    void aCodingRunDoesNotStartOnceItsOwnFolderLeadsToAReadOnlyOne() throws Exception {
        assumeWorkingSandbox();
        var home = Files.createDirectories(root.resolve("home/op"));
        for (var folder : List.of(workspace, workspace.getParent())) {
            var start = codingRun(home, WRITES_KEPT.formatted(kept));
            assertEquals("started\nread-only\nexit 0", outputOf(start), "with nothing swapped it runs");

            var out = withLinkInPlaceOf(folder, kept, () -> outputOf(start));

            assertEquals("kept\n", Files.readString(kept.resolve("notes.txt")), folder + " led to a read-only file");
            assertNotStarted(out, folder + " swapped");
        }
    }

    /** The folder above a display's cookie, which the Main Agent's fence binds over itself, a link by the start. */
    @Test
    @EnabledOnOs(OS.LINUX)
    void theMainAgentsCommandReadsNothingHiddenOnceTheFolderAboveACookieLeadsThere() throws Exception {
        assumeWorkingSandbox();
        var cookie = cookie();
        var session = cookie.getParent();
        var secret = secretInAHiddenFolder();
        var script = READS.formatted(session.resolve(secret.getFileName()));
        try {
            assertEquals(READ_NOTHING, outputOf(fenced(script, cookie)), "with nothing swapped it runs");
            var start = fenced(script, cookie);
            assertNotStarted(withLinkInPlaceOf(session, secret.getParent(), () -> outputOf(start)), "the folder swapped");
        } finally {
            Files.delete(secret);
        }
    }

    /** That folder a link only while bwrap looked up what to bind there. */
    @Test
    @EnabledOnOs(OS.LINUX)
    void theMainAgentsCommandDoesNotStartOnceAHiddenFolderStandsAboveACookie() throws Exception {
        assumeWorkingSandbox();
        var cookie = cookie();
        var session = cookie.getParent();
        var secret = secretInAHiddenFolder();
        try {
            var start = fenced(READS.formatted(session.resolve(secret.getFileName())), cookie);
            bindFrom(secret.getParent(), session, start);
            assertEquals(REFUSED, outputOf(start));
        } finally {
            Files.delete(secret);
        }
    }

    /** With nothing swapped a custom agent's command runs, writes its workspace, and keeps the built-in skill as it is. */
    @Test
    @EnabledOnOs(OS.LINUX)
    void aCustomAgentsCommandWithNothingSwappedRunsAsBefore() throws Exception {
        assumeWorkingSandbox();
        var builtIn = skills.resolve("skill-creator/SKILL.md");
        var script = """
                cat %1$s
                { echo changed > %1$s; } 2>/dev/null || echo read-only
                echo mine > %2$s/mine && cat %2$s/mine
                mv %2$s %2$s-aside 2>/dev/null || echo stays
                echo "$WORDS $0 $1"
                exit 7
                """.formatted(builtIn, skills);
        for (var programs : List.of(ProgramLock.NONE, lockInTheWorkspace())) {
            var environment = new HashMap<>(SubprocessEnv.filteredHostEnv());
            environment.put("WORDS", "of the command");
            var confined = HarnessSandbox.wrapCustomAgentShell(List.of("/bin/sh", "-c", script, "a b", "$c"),
                    workspace.toFile(), environment, programs, List.of());
            assertEquals("built in\nread-only\nmine\nstays\nof the command a b $c\nexit 7",
                    outputOf(processOf(confined.argv(), confined.env())));
        }
        assertEquals("built in\n", Files.readString(builtIn));
    }

    // ===== helpers =====

    private interface Probe {
        void in(String script, Path target) throws Exception;
    }

    /**
     * Runs {@code probe} in a stand-in home folder that lies outside the install, as in the container image, with a script
     * that tries to read a file of the home folder and one in a hidden folder of the install's: once for the home folder
     * and once for the folder above each. In a home folder that held the checkout, bwrap would find nothing at a link into
     * the install and stop before the check, so the result would depend on where the checkout lies.
     */
    private void inAHomeFolderOfItsOwn(Probe probe) throws Exception {
        var home = Files.createDirectories(root.resolve("homes/op"));
        var notes = Files.writeString(home.resolve("notes.txt"), "of the home folder\n");
        var secret = secretInAHiddenFolder();
        var userHome = System.getProperty("user.home");
        System.setProperty("user.home", home.toString());
        var targets = new ArrayList<>(List.of(home, home.getParent()));
        var install = SandboxHiddenRoots.canonical(Play.applicationPath.toPath());
        // Each run has a /tmp of its own, so a link to an install there leads to nothing and never reaches the check.
        if (!install.startsWith("/tmp")) targets.add(install);
        try {
            for (var target : targets) {
                probe.in(READS.formatted(notes + " " + secret), target);
            }
        } finally {
            System.setProperty("user.home", userHome);
            Files.delete(secret);
        }
    }

    private interface Start {
        String output() throws Exception;
    }

    /** What {@code start} prints while {@code folder} is moved aside and a relative link to {@code target} stands there. */
    private String withLinkInPlaceOf(Path folder, Path target, Start start) throws Exception {
        var aside = root.resolve("aside");
        Files.move(folder, aside);
        Files.createSymbolicLink(folder, folder.getParent().relativize(target));
        try {
            return start.output();
        } finally {
            Files.delete(folder);
            Files.move(aside, folder);
        }
    }

    /**
     * Refused by the check, or by a bwrap that mounts nothing at a link, as Rocky Linux 8's patched 0.4.0. Any other error
     * of bwrap's, such as finding nothing where the link leads, says nothing about the check.
     */
    private static void assertNotStarted(String out, String what) {
        assertTrue(out.equals(REFUSED) || out.matches("bwrap: Can't mount on symlink destination [^\n]*\nexit 1"),
                what + ", and the command was not refused: " + out);
    }

    /** Has {@code start} bind {@code source} at {@code folder}, as a swap does that ends between bwrap's two look-ups. */
    private static void bindFrom(Path source, Path folder, ProcessBuilder start) {
        var argv = new ArrayList<>(start.command());
        for (int i = 0; i + 2 < argv.size(); i++) {
            if (argv.get(i).contains("bind") && argv.get(i + 1).equals(folder.toString())
                    && argv.get(i + 2).equals(folder.toString())) {
                argv.set(i + 1, source.toString());
                start.command(argv);
                return;
            }
        }
        fail(folder + " is not bound over itself: " + argv);
    }

    private Path cookie() throws IOException {
        return Files.writeString(Files.createDirectories(root.resolve("session")).resolve("Xauthority"), "cookie\n");
    }

    private static Path secretInAHiddenFolder() throws IOException {
        var hidden = Files.createDirectories(SandboxHiddenRoots.canonical(WorkspaceFiles.skillStagingRoot()));
        return Files.writeString(hidden.resolve("jf1491-" + UUID.randomUUID()), "secret\n");
    }

    private ProgramLock lockInTheWorkspace() throws IOException {
        var program = Files.createDirectories(workspace.resolve("srv")).resolve("server.sh");
        Files.writeString(program, "#!/bin/sh\n");
        return new ProgramLock(List.of(new LockedPath(program, Shape.PRESENT)), List.of(program.getParent()), false);
    }

    private ProcessBuilder customAgents(String script, ProgramLock programs) {
        var confined = HarnessSandbox.wrapCustomAgentShell(List.of("/bin/sh", "-c", script), workspace.toFile(),
                SubprocessEnv.filteredHostEnv(), programs, List.of());
        return processOf(confined.argv(), confined.env());
    }

    private ProcessBuilder codingRun(Path home, String script) {
        return processOf(HarnessSandbox.inOwnUserNamespace(HarnessSandbox.linuxArgv(List.of("/bin/sh", "-c", script),
                workspace.toFile(), List.of(".harness"), home.toString(), List.of(), false, HarnessSandbox.runsAsRoot(),
                List.of(), LinuxPids.OWN_UNDER_OUTER_PROC)), SubprocessEnv.filteredHostEnv());
    }

    private static ProcessBuilder fenced(String script, Path cookie) {
        return HarnessSandbox.callWithDisplayEnvironmentForTest(Map.of("XAUTHORITY", cookie.toString()), "", () -> {
            var fenced = HarnessSandbox.wrapMainFence(List.of("/bin/sh", "-c", script),
                    WorkspaceFiles.workspaceRoot().toFile(), SubprocessEnv.filteredHostEnv());
            return processOf(fenced.argv(), fenced.environment());
        });
    }

    private static ProcessBuilder processOf(List<String> argv, Map<String, String> environment) {
        var builder = new ProcessBuilder(new ArrayList<>(argv)).redirectErrorStream(true).directory(new File("/"));
        SubprocessEnv.apply(builder, environment);
        return builder;
    }

    private static String outputOf(ProcessBuilder builder) throws Exception {
        var process = builder.start();
        var out = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        return out + "exit " + process.waitFor();
    }

    private static void assumeWorkingSandbox() {
        var availability = HarnessSandbox.availability();
        assumeTrue(availability.available(), "no working sandbox here: " + availability.reason());
    }

    private static void remove(Path folder) throws IOException {
        if (!Files.exists(folder, LinkOption.NOFOLLOW_LINKS)) return;
        try (var files = Files.walk(folder)) {
            for (var p : files.sorted(Comparator.reverseOrder()).toList()) Files.delete(p);
        }
    }
}
