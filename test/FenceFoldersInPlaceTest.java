import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import play.Play;
import play.test.UnitTest;
import services.database.DatabaseService;
import tools.HarnessSandbox;
import tools.HarnessSandbox.FencedStart;
import tools.HarnessSandbox.MainFence;
import tools.HarnessSandbox.ProgramLock;
import tools.LockedMountCheck;
import utils.SandboxHiddenRoots;
import utils.SubprocessEnv;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * JF-1572: the Main Agent's fence protects JClaw's own folders by their paths, so on Linux a command behind it, or behind
 * one built on it, can move none of the folders above them, and still moves and links files into and out of those.
 */
class FenceFoldersInPlaceTest extends UnitTest {

    private static final long UID = HarnessSandbox.uid();

    /** An install two folders down, each of which JClaw's user could rename, and a folder of the user's beside it. */
    private Path root;
    private Path projects;
    private Path install;
    private File checkout;
    private File framework;

    @BeforeEach
    void setUp() throws IOException {
        root = SandboxHiddenRoots.canonical(Path.of("/var/tmp")).resolve("jf1572-" + UUID.randomUUID());
        projects = root.resolve("projects");
        install = projects.resolve("jclaw");
        for (var name : List.of("data", "certs", "logs", "workspace", ".git")) Files.createDirectories(install.resolve(name));
        Files.writeString(install.resolve("data/notes.txt"), "hidden\n");
        Files.writeString(Files.createDirectories(projects.resolve("other")).resolve("file.txt"), "of the user\n");
        checkout = Play.applicationPath;
        framework = Play.frameworkPath;
    }

    @AfterEach
    void tearDown() throws IOException {
        Play.applicationPath = checkout;
        Play.frameworkPath = framework;
        DatabaseService.backupsDirForTest = null;
        if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) return;
        try (var files = Files.walk(root)) {
            for (var p : files.sorted(Comparator.reverseOrder()).toList()) Files.delete(p);
        }
    }

    // ===== which folders the fence keeps in place, on any host =====

    /** The install folder is a mount point of the Main Agent's fence, but a coding run's leaves it writable. */
    @Test
    void theFenceKeepsEachFolderAboveItsOwnThatACommandCouldRename() throws IOException {
        var fork = Files.createDirectories(root.resolve("src/play"));
        var main = new MainFence(List.of(install, fork), install.resolve("workspace"),
                List.of(install.resolve("data"), install.resolve("logs")), List.of(), 4242);
        assertEquals(aboveRoot(root, projects, root.resolve("src")), keptInPlace(main));

        var codingRun = new MainFence(List.of(), install.resolve("workspace"),
                List.of(install.resolve("data"), install.resolve("logs")), List.of(), 4242);
        assertEquals(aboveRoot(root, projects, install), keptInPlace(codingRun));
    }

    @Test
    void aFolderInsideAReadOnlyOneNeedsNoKeepingButOneInTheWorkspacesDoes() throws IOException {
        var workspaces = Files.createDirectories(root.resolve("agents/workspace"));
        var kept = Files.createDirectories(workspaces.resolve("moved/kept"));
        var fence = new MainFence(List.of(install), workspaces,
                List.of(install.resolve("data"), Files.createDirectories(install.resolve("data/a/b")),
                        Files.createDirectories(install.resolve("lib/c/d")), kept), List.of(), 4242);

        assertEquals(aboveRoot(root, projects, workspaces.getParent(), kept.getParent()), keptInPlace(fence));
    }

    @Test
    void aFolderInsideAHiddenOneNeedsNoKeeping() throws IOException {
        var codingRun = new MainFence(List.of(), install.resolve("workspace"),
                List.of(install.resolve("data"), Files.createDirectories(install.resolve("data/a/b"))), List.of(), 4242);

        assertEquals(aboveRoot(root, projects, install), keptInPlace(codingRun));
    }

    /** A folder's mode holds nothing against its owner, while a folder in one of root's stays where it is anyway. */
    @Test
    void aFolderInAReadOnlyOneOfTheUsersIsKeptAndOneInASystemFolderIsNot() throws IOException {
        var hidden = List.of(install.resolve("data"), Path.of("/usr/bin/jf1572-absent"));
        var fence = new MainFence(List.of(install), install.resolve("workspace"), hidden, List.of(), 4242);
        Files.setPosixFilePermissions(root, PosixFilePermissions.fromString("r-xr-xr-x"));
        try {
            assertEquals(UID == 0
                            ? aboveRoot(Path.of("/usr"), Path.of("/usr/bin"), root, projects)
                            : List.of(root, projects),
                    keptInPlace(fence));
        } finally {
            Files.setPosixFilePermissions(root, PosixFilePermissions.fromString("rwx------"));
        }
    }

    @Test
    void theFoldersAboveACookieComeAmongThemOutermostFirst() throws IOException {
        var fence = new MainFence(List.of(install), install.resolve("workspace"), List.of(install.resolve("data")),
                List.of(), 4242);
        var session = Files.createDirectories(projects.resolve("other/session"));

        assertEquals(aboveRoot(root, projects, session.getParent(), session),
                HarnessSandbox.foldersKeptInPlace(List.of(session.resolve("Xauthority")), fence, null, List.of(), UID));
    }

    /** As root {@code /tmp} is one of them: tmux's folder and JClaw's attach socket lie in it. */
    @Test
    void theFoldersAboveTheServicesFoldersAndTheAttachSocketComeAmongThem() throws IOException {
        var fence = new MainFence(List.of(install), install.resolve("workspace"), List.of(install.resolve("data")),
                List.of(), 4242);
        var temp = Files.createDirectories(root.resolve("temp"));
        var run = Files.createDirectories(root.resolve("run"));
        var services = List.of("--perms", "0700", "--tmpfs", temp.resolve("tmux-0").toString());

        assertEquals(aboveRoot(root, projects, temp),
                HarnessSandbox.foldersKeptInPlace(List.of(), fence, null, services, UID));
        assertEquals(aboveRoot(root, projects, run),
                HarnessSandbox.foldersKeptInPlace(List.of(), fence, run.resolve(".java_pid4242"), List.of(), UID));
        var inSystemFolders = new MainFence(List.of(), Path.of("/workspace"), List.of(), List.of(), 4242);
        var socket = Path.of("/tmp/.java_pid4242");
        assertEquals(List.of(Path.of("/tmp")),
                HarnessSandbox.foldersKeptInPlace(List.of(), inSystemFolders, socket, List.of(), 0), "as root");
        if (UID != 0) {
            assertEquals(List.of(), HarnessSandbox.foldersKeptInPlace(List.of(), inSystemFolders, socket, List.of(), UID));
        }
    }

    /** It may be closed only for the moment JClaw looks. */
    @Test
    void aFolderJClawCannotLookAtIsKeptInPlaceToo() throws IOException {
        assumeFalse(UID == 0, "root looks into any folder");
        var closed = projects.resolve("a");
        var deepest = Files.createDirectories(closed.resolve("b/c"));
        setMode(closed, "---------");
        try {
            assertEquals(List.of(root, projects, closed, closed.resolve("b"), deepest),
                    HarnessSandbox.renamableFolders(List.of(deepest.resolve("hidden")), UID));
        } finally {
            setMode(closed, "rwx------");
        }
        var missing = projects.resolve("missing");
        assertEquals(List.of(root, projects, missing), HarnessSandbox.renamableFolders(List.of(missing.resolve("a/b")), UID));
    }

    private static void setMode(Path folder, String mode) throws IOException {
        Files.setPosixFilePermissions(folder, PosixFilePermissions.fromString(mode));
    }

    private static List<Path> keptInPlace(MainFence fence) {
        return HarnessSandbox.foldersKeptInPlace(List.of(), fence, null, List.of(), UID);
    }

    /** {@code folders}, after those above them that only root could rename, shallowest first. */
    private List<Path> aboveRoot(Path... folders) {
        var roots = UID == 0 ? Stream.iterate(root.getParent(), p -> p.getParent() != null, Path::getParent) : Stream.<Path>empty();
        return Stream.concat(roots, Arrays.stream(folders)).sorted(Comparator.comparingInt(Path::getNameCount)).toList();
    }

    // ===== the mounts that keep them there, on any host =====

    private static final Path INSTALL = Path.of("/home/op/dev/more/jclaw");

    private static MainFence sampleFence() {
        return new MainFence(List.of(INSTALL, Path.of("/home/op/src/play")), INSTALL.resolve("workspace"),
                List.of(INSTALL.resolve("data"), INSTALL.resolve("logs")), List.of(), 4242);
    }

    private static List<String> argv(List<Path> cookies, List<Path> folders) {
        return HarnessSandbox.mainFenceLinuxArgv(List.of("true"), sampleFence(), null, false, List.of(), cookies, folders);
    }

    /**
     * A folder is mounted over where another view of its parent shows it, in a folder below it that the fence hides, so
     * nothing splits it from the folder above. The view is covered at once, and no check goes ahead of the command.
     */
    @Test
    void aFolderAboveAHiddenOneIsMountedOverInAViewInsideTheHiddenOne() {
        assertEquals(List.of("bwrap", "--unshare-user", "--dev-bind", "/", "/",
                        "--ro-bind-try", "/home/op/dev/more/jclaw", "/home/op/dev/more/jclaw",
                        "--ro-bind-try", "/home/op/src/play", "/home/op/src/play",
                        "--bind", "/home/op/dev/more/jclaw/workspace", "/home/op/dev/more/jclaw/workspace",
                        "--ro-bind", "/home/op", "/home/op/dev/more/jclaw/data",
                        "--tmpfs", "/home/op/dev/more/jclaw/data/dev",
                        "--ro-bind", "/home/op/dev", "/home/op/dev/more/jclaw/data",
                        "--tmpfs", "/home/op/dev/more/jclaw/data/more",
                        "--tmpfs", "/home/op/dev/more/jclaw/data",
                        "--tmpfs", "/home/op/dev/more/jclaw/data",
                        "--tmpfs", "/home/op/dev/more/jclaw/logs", "true"),
                argv(List.of(), List.of(Path.of("/home/op/dev"), Path.of("/home/op/dev/more"))));
    }

    /** With no hidden folder below it, the view goes in the read-only one, ahead of that one's own bind. */
    @Test
    void aFolderAboveAReadOnlyOneAloneIsMountedOverInAViewInsideThatOne() {
        assertEquals(List.of("--ro-bind-try", "/home/op/dev/more/jclaw", "/home/op/dev/more/jclaw",
                        "--ro-bind", "/home/op", "/home/op/src/play",
                        "--tmpfs", "/home/op/src/play/src",
                        "--tmpfs", "/home/op/src/play",
                        "--ro-bind-try", "/home/op/src/play", "/home/op/src/play",
                        "--bind", "/home/op/dev/more/jclaw/workspace", "/home/op/dev/more/jclaw/workspace"),
                argv(List.of(), List.of(Path.of("/home/op/src"))).subList(5, 21));
    }

    @Test
    void aFolderAboveTheWorkspacesAloneIsMountedOverInAViewInsideThemBeforeTheyAreBoundBack() {
        var fence = new MainFence(List.of(INSTALL), Path.of("/home/op/agents/workspace"), List.of(INSTALL.resolve("data")),
                List.of(), 4242);

        assertEquals(List.of("bwrap", "--unshare-user", "--dev-bind", "/", "/",
                        "--ro-bind-try", "/home/op/dev/more/jclaw", "/home/op/dev/more/jclaw",
                        "--ro-bind", "/home/op", "/home/op/agents/workspace",
                        "--tmpfs", "/home/op/agents/workspace/agents",
                        "--tmpfs", "/home/op/agents/workspace",
                        "--bind", "/home/op/agents/workspace", "/home/op/agents/workspace",
                        "--tmpfs", "/home/op/dev/more/jclaw/data", "true"),
                HarnessSandbox.mainFenceLinuxArgv(List.of("true"), fence, null, false, List.of(), List.of(),
                        List.of(Path.of("/home/op/agents"))));
    }

    /** The view goes in a folder the fence empties for a service, before that one is emptied. */
    @Test
    void aFolderAboveAServicesFolderAloneIsMountedOverInAViewInsideThatOne() {
        var services = List.of("--perms", "0700", "--tmpfs", "/srv/temp/tmux-0", "--perms", "1777", "--tmpfs", "/srv/temp/x11");

        assertEquals(List.of("bwrap", "--unshare-user", "--cap-drop", "ALL", "--dev-bind", "/", "/",
                        "--ro-bind", "/srv", "/srv/temp/tmux-0",
                        "--tmpfs", "/srv/temp/tmux-0/temp",
                        "--tmpfs", "/srv/temp/tmux-0",
                        "--perms", "0700", "--tmpfs", "/srv/temp/tmux-0", "--perms", "1777", "--tmpfs", "/srv/temp/x11"),
                HarnessSandbox.mainFenceLinuxArgv(List.of("true"), sampleFence(), null, true, services, List.of(),
                        List.of(Path.of("/srv/temp"))).subList(0, 22));
    }

    /** No folder the fence mounts over lies below it to take a view. */
    @Test
    void aFolderAboveTheAttachSocketAloneIsBoundOverItselfBehindTheCheck() {
        var argv = HarnessSandbox.mainFenceLinuxArgv(List.of("true"), sampleFence(), Path.of("/srv/temp/.java_pid4242"),
                false, List.of(), List.of(), List.of(Path.of("/srv/temp")));

        assertEquals(1, Collections.frequency(argv, LockedMountCheck.MOUNTS), "one check goes ahead of the command");
        assertEquals(List.of("--dev-bind", "/", "/", "--dev-bind-try", "/srv/temp", "/srv/temp", "--ro-bind-try"),
                argv.subList(2, 9));
    }

    @Test
    void aFolderAboveACookieAloneIsStillBoundOverItselfBehindTheCheck() {
        var cookie = Path.of("/home/op/dev/session/Xauthority");
        var argv = argv(List.of(cookie), List.of(Path.of("/home/op/dev"), cookie.getParent()));

        assertEquals(1, Collections.frequency(argv, LockedMountCheck.MOUNTS), "one check goes ahead of the command");
        assertEquals(List.of("--dev-bind", "/", "/", "--dev-bind-try", "/home/op/dev/session", "/home/op/dev/session",
                "--ro-bind-try"), argv.subList(2, 9), "only the cookie's own folder is bound over itself");
    }

    // ===== real runs, on Linux =====

    private static final String READS = "cat %s 2>/dev/null || echo unread";
    private static final String MOVES = "mv %s %s 2>/dev/null && echo moved || echo kept";

    /**
     * The folder above the install, the one above that, the workspaces and, where the fence leaves it writable, the install:
     * for the Main Agent's commands, a stdio MCP server, and a coding run no sandbox key confines.
     */
    @Test
    @EnabledOnOs(OS.LINUX)
    void aFencedCommandRenamesOrRemovesNoFolderTheFenceKeepsInPlace() throws Exception {
        assumeWorkingSandbox();
        Files.createDirectories(install.resolve("workspace/main"));
        var workspaces = install.resolve("workspace");
        for (var fence : Fence.values()) {
            for (var folder : fence == Fence.CODING_RUN ? List.of(projects, install, workspaces) : List.of(projects, workspaces)) {
                var command = FolderMoveScripts.renaming(root, folder);
                var why = fence != Fence.CODING_RUN && folder.equals(workspaces) ? "Read-only file system" : "Device or resource busy";
                assertEquals(FolderMoveScripts.refusedEveryWay(why), fenced(fence, command), fence + ", " + folder);
                assertEquals(FolderMoveScripts.MOVED_EVERY_WAY, FolderMoveScripts.unfenced(command),
                        "with no fence the same command moves " + folder);
            }
            assertEquals("kept\nexit 0", fenced(fence, MOVES.formatted(root, root + ".away")), fence + ", two folders up");
            assertEquals("unread\nexit 0", fenced(fence, READS.formatted(install.resolve("data/notes.txt"))), fence + "");
        }
    }

    /**
     * A mount keeps a folder in place only in the namespace bwrap made it in, so the command gets no other: with one of its
     * own it would leave every mount behind and rename by the descriptor it held.
     */
    @Test
    @EnabledOnOs(OS.LINUX)
    void aFencedCommandCannotLeaveTheMountsThatKeepAFolderInPlace() throws Exception {
        assumeWorkingSandbox();
        for (var fence : Fence.values()) {
            for (var folder : fence == Fence.CODING_RUN ? List.of(projects, install) : List.of(projects)) {
                var command = FolderMoveScripts.leaving(root, folder);

                assertEquals(FolderMoveScripts.CANNOT_LEAVE, fenced(fence, command), fence + ", " + folder);

                var control = FolderMoveScripts.unfenced(command);
                assertTrue(FolderMoveScripts.LEFT_UNFENCED.contains(control), fence + ", " + folder + ", with no fence: " + control);
            }
        }
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    void aFencedCommandGetsAUserNamespaceButNoMountNamespaceByAnyCall() throws Exception {
        assumeWorkingSandbox();
        assertEquals(FolderMoveScripts.NO_MOUNT_NAMESPACE, fenced(Fence.MAIN, FolderMoveScripts.askingForNamespaces(root)));
        assertEquals(FolderMoveScripts.CANNOT_ENTER, fenced(Fence.MAIN, FolderMoveScripts.entering(root)));
    }

    /** With no hidden folder below it, the folder's view goes in the framework's, which stays as readable as it was. */
    @Test
    @EnabledOnOs(OS.LINUX)
    void aFencedCommandMovesNoFolderAboveTheFrameworkAndReadsTheFrameworkAsBefore() throws Exception {
        assumeWorkingSandbox();
        var play = Files.createDirectories(root.resolve("src/play"));
        Files.writeString(play.resolve("play.txt"), "framework\n");
        Play.frameworkPath = play.toFile();
        for (var fence : List.of(Fence.MAIN, Fence.MCP_SERVER)) {
            assertEquals("kept\nplay.txt\nframework\nunchanged\nexit 0", fenced(fence, (MOVES + "; ls -A %3$s; cat %3$s/play.txt;"
                    + " (echo changed > %3$s/play.txt) 2>/dev/null || echo unchanged")
                    .formatted(play.getParent(), root.resolve("moved"), play)), fence + "");
        }
    }

    /** JClaw cannot tell what a folder closed to its user holds, so no fence that covers one in it starts until it is open. */
    @Test
    @EnabledOnOs(OS.LINUX)
    void aFenceIsRefusedWhileAFolderAboveOneItCoversIsClosedToJClaw() throws Exception {
        assumeWorkingSandbox();
        assumeFalse(UID == 0, "root looks into any folder");
        var play = Files.createDirectories(root.resolve("src/play"));
        var backups = Files.createDirectories(root.resolve("kept/deep/backups"));
        Play.frameworkPath = play.toFile();
        DatabaseService.backupsDirForTest = backups;
        for (var fence : Fence.values()) {
            for (var covered : fence == Fence.CODING_RUN ? List.of(backups) : List.of(backups, play)) {
                var closed = covered.equals(play) ? play.getParent() : root.resolve("kept");
                assertEquals("exit 0", fenced(fence, "chmod 000 " + closed), fence + ", " + covered);
                try {
                    var refused = assertThrows(HarnessSandbox.OwnFolderException.class, () -> start(fence, "true"),
                            fence + ", " + covered);
                    assertEquals(("the sandbox cannot cover %s, a folder of JClaw's own: java.nio.file.AccessDeniedException: %s."
                            + " Make %s a folder that JClaw's user can open and write (chmod u+rwx)").formatted(covered,
                            covered.equals(play) ? play : backups.getParent(), closed), refused.getMessage());
                } finally {
                    setMode(closed, "rwx------");
                }
                assertEquals("open again\nexit 0", fenced(fence, "echo open again"), fence + ", " + covered);
            }
        }
    }

    /** JClaw keeps a hidden folder in the workspaces, which takes the view, but where it could not be made they do. */
    @Test
    @EnabledOnOs(OS.LINUX)
    void aCommandMovesNoFolderAboveWorkspacesOfTheirOwnAndWritesInThemAsBefore() throws Exception {
        assumeWorkingSandbox();
        var workspaces = Files.createDirectories(root.resolve("agents/workspace"));
        var fence = new MainFence(List.of(install), workspaces, List.of(install.resolve("data")), List.of(), 4242);

        assertEquals("kept\nexit 0", behind(fence, null, List.of(), (MOVES + "; ls -A %3$s; echo mine > %3$s/file.txt")
                .formatted(workspaces.getParent(), root.resolve("moved"), workspaces)));
        assertEquals("mine\n", Files.readString(workspaces.resolve("file.txt")));
    }

    /** What {@code /tmp} is to a JClaw run as root: it holds tmux's folder, which the fence empties, and the attach socket. */
    @Test
    @EnabledOnOs(OS.LINUX)
    void aCommandMovesNoFolderAboveTheServicesFoldersOrTheAttachSocket() throws Exception {
        assumeWorkingSandbox();
        var temp = root.resolve("temp");
        var tmux = Files.createDirectories(temp.resolve("tmux-0"));
        Files.writeString(tmux.resolve("default"), "outside\n");
        var socket = Files.writeString(temp.resolve(".java_pid4242"), "outside\n");
        var fence = new MainFence(List.of(install), install.resolve("workspace"), List.of(install.resolve("data")),
                List.of(), 4242);
        var moves = MOVES.formatted(temp, root.resolve("moved"));

        assertEquals("kept\nunread\nmine\nexit 0", behind(fence, socket, List.of("--tmpfs", tmux.toString()),
                moves + "; " + READS.formatted(socket) + "; touch %1$s/mine; ls -A %1$s".formatted(tmux)));
        assertEquals("kept\nunread\nexit 0", behind(fence, socket, List.of(), moves + "; " + READS.formatted(socket)),
                "with the socket alone");
        assertEquals("moved\nexit 0", FolderMoveScripts.unfenced(moves), "with no fence the same command moves it");
    }

    /**
     * The start itself, read and not run: were {@code /tmp} left out, a run would move the host's. The secrets proxy's
     * trust folder lies in {@code /tmp} as well and would take the view, so the start is one before any grant made it.
     */
    @Test
    @EnabledOnOs(OS.LINUX)
    void aFencedStartKeepsTmpInPlaceWhereJclawRunsAsRoot() throws Exception {
        assumeWorkingSandbox();
        var running = Class.forName("services.secrets.SecretsCa").getDeclaredField("instance");
        running.setAccessible(true);
        var made = running.get(null);
        running.set(null, null);
        try {
            var tmux = "/tmp/tmux-" + UID;
            var view = List.of("--ro-bind", "/", tmux, "--tmpfs", tmux + "/tmp", "--tmpfs", tmux);
            for (var fence : Fence.values()) {
                var argv = start(fence, "true").argv();
                assertEquals(UID == 0, Collections.indexOfSubList(argv, view) >= 0, fence + ": " + argv);
            }
        } finally {
            running.set(null, made);
        }
    }

    /** bwrap would make it to mount a view in it. */
    @Test
    @EnabledOnOs(OS.LINUX)
    void aFencedStartMakesNoGradleCacheWhereThereIsNone() throws Exception {
        assumeWorkingSandbox();
        var home = Files.createDirectories(root.resolve("home"));
        var userHome = System.getProperty("user.home");
        System.setProperty("user.home", home.toString());
        try {
            assertEquals("started\nexit 0", fenced(Fence.MAIN, "echo started"));
        } finally {
            System.setProperty("user.home", userHome);
        }
        try (var made = Files.list(home)) {
            assertEquals(List.of(), made.toList());
        }
    }

    /** Moved, not copied: the file keeps its inode, which {@code mv} between two mounts would not. */
    @Test
    @EnabledOnOs(OS.LINUX)
    void aFencedCommandStillMovesAndLinksFilesBetweenAKeptFolderAndTheOneAboveIt() throws Exception {
        assumeWorkingSandbox();
        var inside = projects.resolve("other/file.txt");
        var above = root.resolve("file.txt");
        var file = Files.readAttributes(inside, BasicFileAttributes.class).fileKey();

        assertEquals("exit 0", fenced(Fence.MAIN, "mv %s %s && ln %s %s".formatted(inside, above, above, inside)));

        assertEquals(file, Files.readAttributes(above, BasicFileAttributes.class).fileKey(), "moved out");
        assertEquals(file, Files.readAttributes(inside, BasicFileAttributes.class).fileKey(), "and linked back in");
        assertEquals("exit 0", fenced(Fence.MAIN, "rm %s && mv %s %s".formatted(inside, above, inside)));
        assertEquals(file, Files.readAttributes(inside, BasicFileAttributes.class).fileKey(), "moved in");
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    void theOperatorStillMovesTheInstallWhileAFencedCommandRuns() throws Exception {
        assumeWorkingSandbox();
        var running = started(start(Fence.MAIN, "echo started; read -r _; " + READS.formatted(root.resolve("moved/jclaw/data/notes.txt"))));
        try (var out = running.inputReader(StandardCharsets.UTF_8)) {
            assertEquals("started", out.readLine());
            Files.move(projects, root.resolve("moved"));
            running.outputWriter(StandardCharsets.UTF_8).append('\n').close();
            assertEquals("unread", out.readLine(), "what the fence hides stays hidden from the running command");
        } finally {
            running.destroyForcibly();
        }
    }

    /** With a display's cookie in a kept folder the mount check goes ahead of the command, and finds what it was told. */
    @Test
    @EnabledOnOs(OS.LINUX)
    void aFencedCommandStartsWithACookieInAKeptFolder() throws Exception {
        assumeWorkingSandbox();
        var cookie = Files.writeString(Files.createDirectories(projects.resolve("other/session")).resolve("Xauthority"), "c\n");
        var start = HarnessSandbox.callWithDisplayEnvironmentForTest(Map.of("XAUTHORITY", cookie.toString()), "",
                () -> start(Fence.MAIN, "echo started; mv %s %s 2>/dev/null || echo kept; ".formatted(projects, root.resolve("moved"))
                        + READS.formatted(cookie)));

        assertTrue(start.argv().contains(LockedMountCheck.MOUNTS));
        assertEquals("started\nkept\nunread\nexit 0", FolderMoveScripts.outputOf(start.argv(), start.environment()));
    }

    private enum Fence { MAIN, MCP_SERVER, CODING_RUN }

    /** {@code script} behind {@code fence}, as JClaw installed in {@link #install} starts it. */
    private FencedStart start(Fence fence, String script) {
        return inInstall(() -> {
            var argv = List.of("/bin/sh", "-c", script);
            var workspaces = install.resolve("workspace").toFile();
            var environment = SubprocessEnv.filteredHostEnv();
            return switch (fence) {
                case MAIN -> HarnessSandbox.wrapMainFence(argv, workspaces, environment);
                case MCP_SERVER -> HarnessSandbox.wrapMcpServer(argv, workspaces, List.of(), false, environment);
                case CODING_RUN -> HarnessSandbox.wrapCodingRunFence(argv, workspaces, environment, ProgramLock.NONE);
            };
        });
    }

    private <T> T inInstall(Supplier<T> body) {
        Play.applicationPath = install.toFile();
        try {
            return body.get();
        } finally {
            Play.applicationPath = checkout;
        }
    }

    private String fenced(Fence fence, String script) throws Exception {
        var start = start(fence, script);
        return FolderMoveScripts.outputOf(start.argv(), start.environment());
    }

    /** {@code script} behind the mounts of {@code fence}, for what no install of JClaw's own shows. */
    private static String behind(MainFence fence, Path attachSocket, List<String> services, String script) throws Exception {
        var folders = HarnessSandbox.foldersKeptInPlace(List.of(), fence, attachSocket, services, UID);
        return FolderMoveScripts.outputOf(HarnessSandbox.mainFenceLinuxArgv(List.of("/bin/sh", "-c", script), fence, attachSocket,
                HarnessSandbox.runsAsRoot(), services, List.of(), folders), SubprocessEnv.filteredHostEnv());
    }

    private static Process started(FencedStart start) throws IOException {
        return FolderMoveScripts.builder(start.argv(), start.environment()).start();
    }

    private static void assumeWorkingSandbox() {
        var availability = HarnessSandbox.availability();
        assumeTrue(availability.available(), "no working sandbox here: " + availability.reason());
    }
}
