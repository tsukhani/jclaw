import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import play.Play;
import play.test.UnitTest;
import services.ConfigService;
import services.KeptSkillFiles;
import services.database.DatabaseService;
import tools.HarnessSandbox;
import tools.HarnessSandbox.ConfinedShell;
import tools.HarnessSandbox.JclawEditFence;
import tools.HarnessSandbox.LinuxLimits;
import tools.HarnessSandbox.LinuxPids;
import tools.HarnessSandbox.ProgramLock;
import tools.MainFenceSignalFilter;
import utils.SandboxHiddenRoots;
import utils.SubprocessEnv;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * JF-1610: a confined run writes the folder it works in, and JClaw hides folders of its own inside that one by their paths.
 * On Linux such a run moves neither a hidden folder nor one above it, and works in the rest of the folder as before.
 */
class ConfinedFoldersInPlaceTest extends UnitTest {

    private static final String WORKSPACE_PATH_KEY = "jclaw.workspace.path";
    private static final String KEY = "jf1610-key";
    private static final String READS = "cat %s 2>/dev/null || echo unread";
    private static final String MOVES = "mv %s %s 2>/dev/null && echo moved || echo kept";
    private static final String STARTS_A_SANDBOX =
            "bwrap --unshare-user --ro-bind / / true 2>/dev/null && echo started || echo refused";

    /** The confined runs whose folder may hold one JClaw hides: a coding run is refused such a folder. */
    private enum Run { APPROVED_EDIT, MAIN_AGENT }

    private Path root;
    private Path projects;
    private Path jclaw;
    private Path workspaces;
    private File checkout;
    private String savedWorkspaces;
    private String savedKeptFiles;

    @BeforeEach
    void setUp() throws IOException {
        ShellSandboxDefaults.reset();
        checkout = Play.applicationPath;
        savedWorkspaces = Play.configuration.getProperty(WORKSPACE_PATH_KEY);
        savedKeptFiles = Play.configuration.getProperty(KeptSkillFiles.ROOT_PROPERTY);
        root = SandboxHiddenRoots.canonical(Path.of("/var/tmp")).resolve("jf1610-" + UUID.randomUUID());
        projects = root.resolve("projects");
        jclaw = projects.resolve("jclaw");
        workspaces = jclaw.resolve("workspace");
        for (var name : List.of("app", "certs", "data", "logs", "workspace/main", "workspace/agent")) {
            Files.createDirectories(jclaw.resolve(name));
        }
        Files.writeString(jclaw.resolve("certs/.env"), KEY + "\n");
        Play.applicationPath = jclaw.toFile();
        Play.configuration.setProperty(WORKSPACE_PATH_KEY, workspaces.toString());
    }

    @AfterEach
    void tearDown() throws IOException {
        Play.applicationPath = checkout;
        Play.configuration.setProperty(WORKSPACE_PATH_KEY, savedWorkspaces);
        if (savedKeptFiles == null) Play.configuration.remove(KeptSkillFiles.ROOT_PROPERTY);
        else Play.configuration.setProperty(KeptSkillFiles.ROOT_PROPERTY, savedKeptFiles);
        DatabaseService.backupsDirForTest = null;
        ConfigService.set(HarnessSandbox.ACP_SANDBOX_KEY, "");
        ShellSandboxDefaults.reset();
        if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) return;
        try (var files = Files.walk(root)) {
            for (var p : files.sorted(Comparator.reverseOrder()).toList()) Files.delete(p);
        }
    }

    /** The folder {@code run} writes. */
    private Path folderOf(Run run) {
        return run == Run.APPROVED_EDIT ? jclaw : workspaces.resolve("main");
    }

    /** The backup folder, which the operator may put anywhere, two folders down in {@code folder}. */
    private static Path backupsIn(Path folder) throws IOException {
        var backups = Files.createDirectories(folder.resolve("var/kept/backups"));
        Files.writeString(backups.resolve("copy"), KEY + "\n");
        DatabaseService.backupsDirForTest = backups;
        return backups;
    }

    // ===== the mounts, on any host =====

    /** The mounts an approved edit of {@link #jclaw} gets after the one that makes the checkout writable. */
    private List<String> mountsHiding(Path... hidden) {
        var argv = MountCheckFixture.withoutCheck(HarnessSandbox.jclawEditLinuxArgv(List.of("true"),
                new JclawEditFence(jclaw, List.of(), List.of(hidden)), List.of(), "/nonexistent-jf1610", false, List.of(),
                LinuxPids.OWN));
        var writable = Collections.indexOfSubList(argv, List.of("--bind", jclaw.toString(), jclaw.toString()));
        return argv.subList(writable + 3, argv.size() - 1);
    }

    /**
     * Each folder on the way to a hidden one is mounted over where another view of its parent shows it, in the first hidden
     * folder below it, so nothing splits it from the folder above. The view is covered at once.
     */
    @Test
    void aFolderAboveAHiddenOneIsMountedOverInAViewInsideTheHiddenOne() throws IOException {
        var certs = jclaw.resolve("certs");
        var backups = backupsIn(jclaw);
        var logs = Files.createDirectories(jclaw.resolve("var/more/logs"));

        assertEquals(List.of("--tmpfs", certs + "",
                "--ro-bind", jclaw + "", backups + "", "--tmpfs", backups + "/var",
                "--ro-bind", jclaw + "/var", backups + "", "--tmpfs", backups + "/kept",
                "--tmpfs", backups + "",
                "--tmpfs", backups + "",
                "--ro-bind", jclaw + "/var", logs + "", "--tmpfs", logs + "/more",
                "--tmpfs", logs + "",
                "--tmpfs", logs + ""), mountsHiding(certs, backups, logs));
    }

    /** Nothing beneath a hidden folder is the run's to change, and nothing outside the one it writes. */
    @Test
    void aFolderInsideAHiddenOneOrOutsideTheRunsOwnNeedsNoKeeping() throws IOException {
        var certs = jclaw.resolve("certs");
        var inside = Files.createDirectories(certs.resolve("deep/backups"));
        var elsewhere = Files.createDirectories(projects.resolve("other/deep/backups"));

        assertEquals(List.of("--tmpfs", certs + "", "--tmpfs", inside + "", "--tmpfs", elsewhere + ""),
                mountsHiding(certs, inside, elsewhere));
    }

    /** What the Main Agent's command gets under {@code shell.sandbox}: each folder a view shows, and where the view is. */
    private List<String> viewsInTheMainAgentsShell() {
        var argv = HarnessSandbox.linuxArgv(List.of("true"), workspaces.resolve("main").toFile(), List.of(),
                HarnessSandbox.SHELL_SANDBOX_KEY, List.of(), LinuxPids.OWN);
        return IntStream.range(0, argv.size() - 2).filter(i -> argv.get(i).equals("--ro-bind"))
                .filter(i -> !argv.get(i + 1).equals(argv.get(i + 2)))
                .mapToObj(i -> argv.get(i + 1) + " in " + argv.get(i + 2) + ", over " + argv.get(i + 4)).toList();
    }

    @Test
    void theMainAgentsConfinedShellKeepsTheFoldersAboveABackupFolderInItsWorkspace() throws IOException {
        DatabaseService.backupsDirForTest = Files.createDirectories(projects.resolve("other/deep/backups"));
        assertEquals(List.of(), viewsInTheMainAgentsShell());

        assertEquals(viewsOfVarAndKeptIn(backupsIn(workspaces.resolve("main"))), viewsInTheMainAgentsShell());
    }

    /** The views that keep {@code var} and {@code var/kept} of the Main Agent's workspace in place, each in {@code hidden}. */
    private List<String> viewsOfVarAndKeptIn(Path hidden) {
        var main = workspaces.resolve("main");
        return List.of("%s in %s, over %s/var".formatted(main, hidden, hidden),
                "%s/var in %s, over %s/kept".formatted(main, hidden, hidden));
    }

    @Test
    void theMainAgentsConfinedShellKeepsTheFoldersAboveTheKeptSkillFilesInItsWorkspace() {
        DatabaseService.backupsDirForTest = projects.resolve("other/backups");
        var skills = workspaces.resolve("main/var/kept/skills");
        Play.configuration.setProperty(KeptSkillFiles.ROOT_PROPERTY, skills.toString());

        assertEquals(viewsOfVarAndKeptIn(skills), viewsInTheMainAgentsShell());
    }

    /** JClaw makes it before it looks for the folders above it, and bwrap would make them where nothing kept them in place. */
    @Test
    void theMainAgentsConfinedShellKeepsTheFoldersAboveABackupFolderThatIsNotThereYet() {
        var backups = workspaces.resolve("main/var/kept/backups");
        DatabaseService.backupsDirForTest = backups;

        assertEquals(viewsOfVarAndKeptIn(backups), viewsInTheMainAgentsShell());
    }

    /** What a custom agent's command gets mounted at the workspaces and in them, in order. */
    private List<String> mountsInTheWorkspacesOfAnAgent(Path backups) {
        var agent = workspaces.resolve("agent");
        var argv = HarnessSandbox.customAgentLinuxArgv(List.of("true"), agent.toFile(), List.of(), "/nonexistent-jf1610",
                new LinuxLimits(List.of(workspaces, backups), false, false, List.of(), LinuxPids.SHARED, ProgramLock.NONE));
        return IntStream.range(0, argv.size() - 1).filter(i -> argv.get(i).matches("--(ro-)?bind(-try)?|--tmpfs"))
                .filter(i -> argv.get(i + 1).startsWith(workspaces + "")).mapToObj(i -> argv.get(i) + " " + argv.get(i + 1)).toList();
    }

    /** Bound back after the hidden folder is covered, {@code skills/} would show one that lies in it. */
    @Test
    void aCustomAgentsSkillsFolderIsBoundBackOnlyWithItsWorkspace() throws IOException {
        var agent = workspaces.resolve("agent");
        var skills = agent.resolve("skills");
        var builtIn = Files.createDirectories(skills.resolve("skill-creator"));

        assertEquals(List.of("--tmpfs " + workspaces, "--bind " + agent, "--bind-try " + skills, "--ro-bind-try " + builtIn),
                mountsInTheWorkspacesOfAnAgent(projects.resolve("other/backups")));

        for (var backups : List.of(agent.resolve("var/backups"), skills.resolve("kept/backups"))) {
            assertEquals(List.of("--bind " + agent, "--tmpfs " + workspaces, "--tmpfs " + backups, "--ro-bind-try " + builtIn),
                    mountsInTheWorkspacesOfAnAgent(backups));
        }
    }

    // ===== real runs, on Linux =====

    /** {@code script} as JClaw starts it for {@code run}, installed in {@link #jclaw}. */
    private ConfinedShell start(Run run, String script) {
        var argv = List.of("/bin/sh", "-c", script);
        var environment = SubprocessEnv.filteredHostEnv();
        if (run == Run.APPROVED_EDIT) {
            return new ConfinedShell(HarnessSandbox.wrapJclawEdit(argv, JclawEditFence.strict(), List.of()), environment);
        }
        ConfigService.set(HarnessSandbox.SHELL_SANDBOX_KEY, "true");
        return HarnessSandbox.wrapKeyConfinedShell(argv, folderOf(run).toFile(), false, environment);
    }

    private String confined(Run run, String script) throws Exception {
        return outputOf(start(run, script));
    }

    private String customAgents(String script) throws Exception {
        return outputOf(HarnessSandbox.wrapCustomAgentShell(List.of("/bin/sh", "-c", script),
                workspaces.resolve("agent").toFile(), SubprocessEnv.filteredHostEnv()));
    }

    private static String outputOf(ConfinedShell start) throws Exception {
        return FolderMoveScripts.outputOf(start.argv(), start.env());
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    void aConfinedRunRenamesOrRemovesNeitherAHiddenFolderNorOneAboveIt() throws Exception {
        assumeWorkingSandbox();
        for (var run : Run.values()) {
            var folder = folderOf(run);
            var backups = backupsIn(folder);
            for (var kept : List.of(folder.resolve("var"), folder.resolve("var/kept"), backups)) {
                var command = FolderMoveScripts.renaming(folder, kept);
                assertEquals(FolderMoveScripts.refusedEveryWay("Device or resource busy"), confined(run, command),
                        run + ", " + kept);
                assertEquals(FolderMoveScripts.MOVED_EVERY_WAY, FolderMoveScripts.unfenced(command),
                        "with no sandbox the same command moves " + kept);
            }
        }
    }

    /** JClaw makes the folder and those above it before the run starts, or the run could move what bwrap makes for its mount. */
    @Test
    @EnabledOnOs(OS.LINUX)
    void aConfinedRunRenamesNoFolderAboveAHiddenOneThatWasNotThereYet() throws Exception {
        assumeWorkingSandbox();
        for (var run : Run.values()) {
            var folder = folderOf(run);
            var backups = folder.resolve("new/deep/backups");
            DatabaseService.backupsDirForTest = backups;
            assertFalse(Files.exists(folder.resolve("new")), run + "");

            assertEquals("Device or resource busy\n".repeat(3) + "exit 0", confined(run,
                    "perl -e 'print rename($_, \"$_.away\") ? \"moved\" : $!, \"\\n\" for @ARGV' %s %s %s"
                            .formatted(folder.resolve("new"), folder.resolve("new/deep"), backups)), run + "");

            Files.writeString(backups.resolve("copy"), KEY + "\n");
            assertEquals("unread\nexit 0", confined(run, READS.formatted(backups.resolve("copy"))), run + "");
        }
    }

    /** The next run's sandbox hides the folder by the same path. */
    @Test
    @EnabledOnOs(OS.LINUX)
    void whatAConfinedRunTriedToMoveStaysHiddenFromTheNext() throws Exception {
        assumeWorkingSandbox();
        for (var run : Run.values()) {
            var folder = folderOf(run);
            var backups = backupsIn(folder);
            var moved = folder.resolve("moved");

            assertEquals("kept\nexit 0", confined(run, MOVES.formatted(folder.resolve("var"), moved)), run + "");
            assertEquals("unread\nunread\nexit 0", confined(run, READS.formatted(moved.resolve("kept/backups/copy")) + "; "
                    + READS.formatted(backups.resolve("copy"))), run + "");
            assertEquals(KEY + "\n", Files.readString(backups.resolve("copy")), run + "");
        }
    }

    /** A mount keeps a folder in place only in the namespace bwrap made it in, so the run gets no other. */
    @Test
    @EnabledOnOs(OS.LINUX)
    void aConfinedRunCannotLeaveTheMountsThatKeepAFolderInPlace() throws Exception {
        assumeWorkingSandbox();
        for (var run : Run.values()) {
            var folder = folderOf(run);
            var backups = backupsIn(folder);
            for (var kept : List.of(folder.resolve("var"), folder.resolve("var/kept"), backups)) {
                assertEquals(FolderMoveScripts.CANNOT_LEAVE, confined(run, FolderMoveScripts.leaving(folder, kept)),
                        run + ", " + kept);
            }
            assertEquals(FolderMoveScripts.NO_MOUNT_NAMESPACE, confined(run, FolderMoveScripts.askingForNamespaces(folder)),
                    run + "");
            var entering = FolderMoveScripts.entering(folder);
            assertEquals(FolderMoveScripts.CANNOT_ENTER, confined(run, entering), run + "");
            var control = FolderMoveScripts.unfenced(entering);
            assertTrue(FolderMoveScripts.ENTERED_UNFENCED.contains(control), run + ", with no sandbox: " + control);
        }
        assertEquals(FolderMoveScripts.CANNOT_LEAVE,
                confined(Run.APPROVED_EDIT, FolderMoveScripts.leaving(jclaw, jclaw.resolve("certs"))));
    }

    /** Moved, not copied: the file keeps its inode, which {@code mv} between two mounts would not. */
    @Test
    @EnabledOnOs(OS.LINUX)
    void aConfinedRunStillMakesRenamesLinksAndDeletesAroundAKeptFolder() throws Exception {
        assumeWorkingSandbox();
        for (var run : Run.values()) {
            var folder = folderOf(run);
            var backups = backupsIn(folder);
            for (var in : List.of(folder, folder.resolve("var"), folder.resolve("var/kept"))) {
                assertEquals("f\nexit 0", confined(run, ("cd %1$s && mkdir -p %1$s/a/b && echo x > a/f && mv a c && mkdir d"
                        + " && mv c/b d/b && rmdir d/b d && ls c && rm -r c").formatted(in)), run + ", " + in);
            }
            var inside = Files.writeString(folder.resolve("var/file.txt"), "mine\n");
            var above = folder.resolve("file.txt");
            var file = Files.readAttributes(inside, BasicFileAttributes.class).fileKey();
            assertEquals("exit 0", confined(run, "mv %s %s && ln %s %s".formatted(inside, above, above, inside)));
            assertEquals(file, Files.readAttributes(above, BasicFileAttributes.class).fileKey(), run + ", moved out");
            assertEquals(file, Files.readAttributes(inside, BasicFileAttributes.class).fileKey(), run + ", and linked back in");
            assertEquals("exit 0", confined(run, "rm %s && mv %s %s".formatted(inside, above, inside)));
            assertEquals(file, Files.readAttributes(inside, BasicFileAttributes.class).fileKey(), run + ", moved in");
            try (var left = Files.list(backups)) {
                assertEquals(List.of(backups.resolve("copy")), left.toList(), run + ", the hidden folder");
            }
        }
    }

    /**
     * A sandbox starts in {@code argv}, which runs {@link #STARTS_A_SANDBOX}, as in a bwrap of the test's own with the same
     * capabilities: the host decides that, and as root JClaw drops those it takes. Under a container's
     * read-only {@code /proc} none starts either way, and the bwrap that tried leaves a process that holds the output open.
     */
    private static void assertStartsASandboxWhereTheHostLetsIt(List<String> argv) throws Exception {
        assertEquals("bwrap", argv.getFirst());
        if (!argv.contains("--proc")) return;
        var plain = new ArrayList<>(List.of("bwrap", "--unshare-user", "--unshare-pid", "--ro-bind", "/", "/", "--dev", "/dev",
                "--proc", "/proc"));
        if (argv.contains("--cap-drop")) plain.addAll(List.of("--cap-drop", "ALL"));
        plain.addAll(List.of("/bin/sh", "-c", STARTS_A_SANDBOX));
        var environment = SubprocessEnv.filteredHostEnv();
        assertEquals(FolderMoveScripts.outputOf(plain, environment), FolderMoveScripts.outputOf(argv, environment));
    }

    /** A sandbox of the run's own, such as one a coding harness puts its commands in, does not start with the filter loaded. */
    @Test
    @EnabledOnOs(OS.LINUX)
    void aRunWhoseFolderHoldsAHiddenOneLoadsTheFilterAndStartsNoSandboxOfItsOwn() throws Exception {
        assumeWorkingSandbox();
        DatabaseService.backupsDirForTest = Files.createDirectories(projects.resolve("other/backups"));
        assertStartsASandboxWhereTheHostLetsIt(start(Run.MAIN_AGENT, STARTS_A_SANDBOX).argv());

        backupsIn(folderOf(Run.MAIN_AGENT));
        var filter = jclaw.resolve("data/confined-run-mounts-" + ProcessHandle.current().pid() + ".bpf");
        for (var run : Run.values()) {
            assertEquals(List.of("/bin/sh", "-c", "exec \"$@\" 9<\"$0\"", filter.toString()),
                    start(run, "true").argv().subList(0, 4), run + "");
            assertEquals("refused\nexit 0", confined(run, STARTS_A_SANDBOX), run + "");
        }
        assertArrayEquals(MainFenceSignalFilter.compileMountNamespaces(System.getProperty("os.arch")),
                Files.readAllBytes(filter));
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    void aRunWhoseFolderHoldsAHiddenOneIsRefusedWhereTheFilterCannotLoad() throws Exception {
        assumeWorkingSandbox();
        backupsIn(folderOf(Run.MAIN_AGENT));
        var noSeccomp = List.of("/bin/sh", "-c", "echo 'bwrap: prctl(PR_SET_SECCOMP): Invalid argument'; exit 1");
        for (var run : Run.values()) {
            var noTable = MainFenceSignalFilter.callWithSourceForTest("riscv64", root, () -> assertThrows(
                    HarnessSandbox.SandboxUnavailableException.class, () -> start(run, "true")));
            assertEquals("'bwrap' cannot load the filter that keeps a confined run in its sandbox: no syscall table for the"
                    + " architecture riscv64", noTable.getMessage(), run + "");
            var refused = HarnessSandbox.callWithMainFenceProbeForTest(noSeccomp, () -> assertThrows(
                    HarnessSandbox.SandboxUnavailableException.class, () -> start(run, "true")));
            assertEquals("'bwrap' cannot load the filter that keeps a confined run in its sandbox: bwrap:"
                    + " prctl(PR_SET_SECCOMP): Invalid argument", refused.getMessage(), run + "");
        }
    }

    /**
     * JClaw cannot tell what a folder closed to its user holds, so it starts no run that would write there until the folder is
     * open. Nor does it follow the link the operator named the hidden folder by anew meanwhile. Root looks into any folder.
     */
    @Test
    @EnabledOnOs(OS.LINUX)
    void aRunIsRefusedWhileAFolderAboveAHiddenOneIsClosedToJClaw() throws Exception {
        assumeWorkingSandbox();
        for (var run : Run.values()) {
            var folder = folderOf(run);
            var backups = backupsIn(folder);
            var closed = folder.resolve("var");
            var decoy = Files.createDirectories(folder.resolve("decoy"));
            var reads = "chmod 700 %s; ".formatted(closed) + READS.formatted(backups.resolve("copy"));
            for (var linked : List.of(false, true)) {
                var link = Files.createSymbolicLink(folder.resolve("link-" + linked), backups);
                DatabaseService.backupsDirForTest = linked ? link : backups;
                var why = run + ", named by a link: " + linked;

                assertEquals("exit 0", confined(run, "chmod 000 %s && ln -sfn %s %s".formatted(closed, decoy, link)), why);

                try {
                    if (HarnessSandbox.runsAsRoot()) {
                        assertEquals("unread\nexit 0", confined(run, reads), why);
                    } else {
                        var refused = assertThrows(HarnessSandbox.OwnFolderException.class, () -> start(run, reads), why);
                        assertEquals(("the sandbox cannot cover %1$s, a folder of JClaw's own: java.nio.file."
                                + "AccessDeniedException: %2$s. Make %3$s a folder that JClaw's user can open and write"
                                + " (chmod u+rwx)").formatted(backups, backups.getParent(), closed), refused.getMessage(), why);
                    }
                } finally {
                    Files.setPosixFilePermissions(closed, PosixFilePermissions.fromString("rwx------"));
                }
                assertEquals("unread\nexit 0", confined(run, reads), why + ", open again");
                assertEquals(backups, DatabaseService.backupsDir(), why);
            }
        }
    }

    /** JClaw binds back no workspace that holds a hidden folder, so nothing of the host's there is the command's to change. */
    @Test
    @EnabledOnOs(OS.LINUX)
    void aCustomAgentsCommandMovesNothingInAWorkspaceThatHoldsAHiddenFolder() throws Exception {
        assumeWorkingSandbox();
        var agent = workspaces.resolve("agent");
        var skills = agent.resolve("skills");
        var builtIn = Files.writeString(Files.createDirectories(skills.resolve("skill-creator")).resolve("SKILL.md"), "built in\n");
        var inSkills = Files.createDirectories(skills.resolve("kept/backups"));
        Files.writeString(inSkills.resolve("copy"), KEY + "\n");
        DatabaseService.backupsDirForTest = inSkills;
        assertEquals("built in\nunread\nexit 0", customAgents("cat %s; ".formatted(builtIn) + READS.formatted(inSkills.resolve("copy"))
                + "; mkdir -p %1$s/mine; mv %1$s/kept %1$s/moved 2>/dev/null; true".formatted(skills)));
        try (var left = Files.list(skills)) {
            assertEquals(List.of(inSkills.getParent(), builtIn.getParent()), left.sorted().toList());
        }

        var backups = backupsIn(agent);
        var moved = agent.resolve("moved");
        assertEquals("kept\nexit 0", customAgents(MOVES.formatted(agent.resolve("var"), moved)));
        assertEquals("unread\nunread\nexit 0", customAgents(READS.formatted(moved.resolve("kept/backups/copy")) + "; "
                + READS.formatted(backups.resolve("copy"))));
        assertEquals(KEY + "\n", Files.readString(backups.resolve("copy")));
    }

    private interface Shell {
        String run(String script) throws Exception;
    }

    /** {@code shell}, which writes {@code folder}, puts another link in place of the operator's to the backup folder, or none. */
    private void assertNextCommandStillReadsNothing(String who, Path folder, Shell shell) throws Exception {
        var decoy = Files.createDirectories(root.resolve("decoy"));
        for (var way : List.of("rm %1$s", "mv %1$s %1$s.away", "ln -sfn %2$s %1$s", "rm %1$s && mkdir %1$s")) {
            var id = UUID.randomUUID();
            var elsewhere = Files.createDirectories(root.resolve("elsewhere-" + id + "/backups"));
            Files.writeString(elsewhere.resolve("copy"), KEY + "\n");
            var link = Files.createSymbolicLink(folder.resolve("backups-" + id), elsewhere);
            DatabaseService.backupsDirForTest = link;
            var why = who + ", " + way;

            assertEquals("exit 0", shell.run(way.formatted(link, decoy)), why);
            assertFalse(Files.exists(link) && Files.isSameFile(link, elsewhere), why);

            assertEquals("unread\nexit 0", shell.run(READS.formatted(elsewhere.resolve("copy"))), why);
            assertEquals(elsewhere, DatabaseService.backupsDir(), why);
            assertEquals(KEY + "\nexit 0", FolderMoveScripts.unfenced(READS.formatted(elsewhere.resolve("copy"))), why);
        }
    }

    /** JClaw followed that link when it started (JF-1611), so what a command makes of it since changes no sandbox. */
    @Test
    @EnabledOnOs(OS.LINUX)
    void aLinkToAHiddenFolderThatAConfinedCommandReplacedOpensNothingToTheNext() throws Exception {
        assumeWorkingSandbox();
        for (var run : Run.values()) {
            assertNextCommandStillReadsNothing(run + "", folderOf(run), script -> confined(run, script));
        }
        assertNextCommandStillReadsNothing("a custom agent", workspaces.resolve("agent"), this::customAgents);
    }

    /** JF-1574 refuses the folder that holds the install. The one beside it is all such a run writes. */
    @Test
    @EnabledOnOs(OS.LINUX)
    void aConfinedCodingRunIsRefusedTheFolderThatHoldsTheInstallAndMovesNoneOfItFromAProjectBesideIt() throws Exception {
        assumeWorkingSandbox();
        ConfigService.set(HarnessSandbox.ACP_SANDBOX_KEY, "true");
        var refused = assertThrows(HarnessSandbox.SandboxUnavailableException.class,
                () -> CodingRunProbe.confined(projects, CodingRunProbe.CLAUDE, "true"));
        assertEquals("sandbox: %s, the folder the coding run would work in, holds %s, a folder JClaw runs from or keeps its own"
                .formatted(projects, jclaw) + " files in, which a confined run may not change. Give the run a folder of its own,"
                + " such as a project folder, and start it again", refused.getMessage());

        var beside = Files.createDirectories(projects.resolve("beside"));
        var taken = beside.resolve("taken");
        var script = String.join("; ", "mkdir -p a/b && echo x > a/f && mv a c && rmdir c/b && ls c && rm -r c",
                MOVES.formatted(jclaw, taken), MOVES.formatted(jclaw, projects.resolve("moved")),
                "touch %s/new 2>/dev/null && echo changed || echo unchanged".formatted(jclaw),
                READS.formatted(jclaw.resolve("certs/.env")));
        assertEquals(new CodingRunProbe.Outcome(0, "f\nkept\nkept\nunchanged\nunread\n"),
                CodingRunProbe.confined(beside, CodingRunProbe.CLAUDE, script));

        assertEquals(KEY + "\n", Files.readString(jclaw.resolve("certs/.env")));
    }

    /** A harness may put each of its commands in a sandbox. */
    @Test
    @EnabledOnOs(OS.LINUX)
    void aConfinedCodingRunStartsASandboxOfItsOwnWhereTheHostLetsIt() throws Exception {
        assumeWorkingSandbox();
        ConfigService.set(HarnessSandbox.ACP_SANDBOX_KEY, "true");
        var beside = Files.createDirectories(projects.resolve("beside"));

        assertStartsASandboxWhereTheHostLetsIt(HarnessSandbox.wrap(List.of("/bin/sh", "-c", STARTS_A_SANDBOX), beside.toFile(),
                CodingRunProbe.CLAUDE, HarnessSandbox.ACP_SANDBOX_KEY, false));
    }

    private static void assumeWorkingSandbox() {
        var availability = HarnessSandbox.availability();
        assumeTrue(availability.available(), "no working sandbox here: " + availability.reason());
    }
}
