import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import play.Play;
import play.test.UnitTest;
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
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.stream.Stream;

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
        if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) return;
        try (var files = Files.walk(root)) {
            for (var p : files.sorted(Comparator.reverseOrder()).toList()) Files.delete(p);
        }
    }

    // ===== which folders the fence keeps in place, on any host =====

    /** The install folder is a mount point of the Main Agent's fence, but a coding run's leaves it writable. */
    @Test
    void theFenceKeepsEachFolderAboveItsOwnThatACommandCouldRename() throws IOException {
        var framework = Files.createDirectories(root.resolve("src/play"));
        var main = new MainFence(List.of(install, framework), install.resolve("workspace"),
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

    private static List<Path> keptInPlace(MainFence fence) {
        return HarnessSandbox.foldersKeptInPlace(List.of(), fence, null, List.of(), UID);
    }

    /** {@code folders}, after those above them that only root could rename, shallowest first. */
    private List<Path> aboveRoot(Path... folders) {
        var roots = UID == 0 ? Stream.iterate(root.getParent(), p -> p.getParent() != null, Path::getParent) : Stream.<Path>of();
        return Stream.concat(roots, Stream.of(folders)).sorted(Comparator.comparingInt(Path::getNameCount)).toList();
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

    private static final String ARCH = System.getProperty("os.arch");
    private static final String READS = "cat %s 2>/dev/null || echo unread";
    private static final String MOVES = "mv %s %s 2>/dev/null && echo moved || echo kept";

    /** Each way to rename a folder, tried in turn and undone where it worked. */
    private static final String RENAMES = """
            my ($renameat2, $folder, $other) = ($ARGV[0] eq "aarch64" ? 276 : 316, $ARGV[1], $ARGV[2]);
            my ($above, $name) = $folder =~ m{^(.*)/(.*)$};
            open(my $held, "<", $above) or die;
            my ($cwd, $away, $new) = (-100, "$folder.away", "$name.away");
            sub at { syscall($renameat2, @_) == 0 }
            sub worked { print "$_[0]: ", $_[1] ? "moved" : $!, "\\n"; $_[1] }
            worked("by its path", rename($folder, $away)) and rename($away, $folder);
            worked("exchanged with another", at($cwd, $folder, $cwd, $other, 2)) and at($cwd, $folder, $cwd, $other, 2);
            worked("by /proc/self/root", rename("/proc/self/root$folder", "/proc/self/root$away")) and rename($away, $folder);
            worked("by a descriptor", at(fileno($held), $name, fileno($held), $new, 0)) and rename($away, $folder);
            worked("removed", rmdir($folder));
            """;

    /**
     * The folder above the install, the one above that, the workspaces and, where the fence leaves it writable, the install:
     * for the Main Agent's commands, a stdio MCP server, and a coding run no sandbox key confines.
     */
    @Test
    @EnabledOnOs(OS.LINUX)
    void aFencedCommandRenamesOrRemovesNoFolderTheFenceKeepsInPlace() throws Exception {
        assumeWorkingSandbox();
        Files.createDirectories(install.resolve("workspace/main"));
        var script = Files.writeString(root.resolve("renames.pl"), RENAMES);
        var workspaces = install.resolve("workspace");
        for (var fence : Fence.values()) {
            for (var folder : fence == Fence.CODING_RUN ? List.of(projects, install, workspaces) : List.of(projects, workspaces)) {
                var command = "perl %s %s %s %s".formatted(script, ARCH, folder,
                        Files.createDirectories(folder.resolveSibling("exchanged")));
                var why = fence != Fence.CODING_RUN && folder.equals(workspaces) ? "Read-only file system" : "Device or resource busy";
                assertEquals("""
                        by its path: %1$s
                        exchanged with another: %1$s
                        by /proc/self/root: %1$s
                        by a descriptor: %1$s
                        removed: %1$s
                        exit 0""".formatted(why), fenced(fence, command), fence + ", " + folder);
                assertEquals("""
                        by its path: moved
                        exchanged with another: moved
                        by /proc/self/root: moved
                        by a descriptor: moved
                        removed: Directory not empty
                        exit 0""", unfenced(command), "with no fence the same command moves " + folder);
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
        // The bare system calls: unshare(1) maps no root in the fence, and not every distribution ships pivot_root(8).
        var script = Files.writeString(root.resolve("leave.pl"), """
                my ($unshare, $mount, $pivot, $umount, $renameat2) = $ARGV[0] eq "aarch64" ? (97, 40, 41, 39, 276)
                    : (272, 165, 155, 166, 316);
                my ($above, $name, $away) = ($ARGV[1], $ARGV[2], "$ARGV[2].away");
                my ($top, $empty, $here, $old) = ("/", "$above/empty", ".", "old");
                sub call { syscall($_[0], @_[1 .. $#_]) == 0 }
                open(my $held, "<", $above) or die;
                if (!call($unshare, 0x10020000)) {
                    print "no namespace of its own: $!\\n";
                } elsif (!call($mount, $top, $top, 0, 0x44000, 0)) {
                    print "a namespace of its own, whose mounts it cannot change: $!\\n";
                    exit;
                } else {
                    call($mount, $empty, $empty, 0, 0x1000, 0) && chdir($empty) && call($pivot, $here, $old) && chdir("/")
                        && call($umount, $old, 2) or die "$!\\n";
                    print -e "/usr" ? "" : "left every mount\\n";
                }
                my $moved = call($renameat2, fileno($held), $name, fileno($held), $away, 0);
                print $moved ? "moved" : $!, "\\n";
                call($renameat2, fileno($held), $away, fileno($held), $name, 0) or die "$!\\n" if $moved;
                """);
        var outcomes = List.of("left every mount\nmoved\nexit 0",
                // A host that gives no user a mount namespace.
                "no namespace of its own: Operation not permitted\nmoved\nexit 0",
                // Ubuntu, whose AppArmor (kernel.apparmor_restrict_unprivileged_userns) grants one and refuses its mounts.
                "a namespace of its own, whose mounts it cannot change: Permission denied\nexit 0");
        for (var fence : Fence.values()) {
            for (var folder : fence == Fence.CODING_RUN ? List.of(projects, install) : List.of(projects)) {
                Files.createDirectories(folder.resolveSibling("empty/old"));
                var command = "perl %s %s %s %s".formatted(script, ARCH, folder.getParent(), folder.getFileName());

                assertEquals("no namespace of its own: Operation not permitted\nDevice or resource busy\nexit 0",
                        fenced(fence, command), fence + ", " + folder);

                var control = unfenced(command);
                assertTrue(outcomes.contains(control), fence + ", " + folder + ", with no fence: " + control);
            }
        }
    }

    /** {@code clone3}'s answer sends a C library to {@code clone}, and a user namespace alone leaves the mounts as they are. */
    @Test
    @EnabledOnOs(OS.LINUX)
    void aFencedCommandGetsAUserNamespaceButNoMountNamespaceByAnyCall() throws Exception {
        assumeWorkingSandbox();
        var script = Files.writeString(root.resolve("namespaces.pl"), """
                $| = 1;
                my ($clone, $unshare) = $ARGV[0] eq "aarch64" ? (220, 97) : (56, 272);
                sub made {
                    my ($call, $child) = @_;
                    exit 0 if $child == 0;
                    print "$call: ", $child < 0 ? $! : "made", "\\n";
                }
                made("clone", syscall($clone, 0x10020011, 0, 0, 0, 0));
                my $asked = pack("Q11", 0x10020000, 0, 0, 0, 17, 0, 0, 0, 0, 0, 0);
                made("clone3", syscall(435, $asked, 88));
                print "unshare: ", syscall($unshare, 0x10020000) == 0 ? "made" : $!, "\\n";
                print "a user namespace alone: ", syscall($unshare, 0x10000000) == 0 ? "made" : $!, "\\n";
                """);

        assertEquals("""
                clone: Operation not permitted
                clone3: Function not implemented
                unshare: Operation not permitted
                a user namespace alone: made
                exit 0""", fenced(Fence.MAIN, "perl %s %s".formatted(script, ARCH)));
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
        assertEquals("moved\nexit 0", unfenced(moves), "with no fence the same command moves it");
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
        assertEquals("started\nkept\nunread\nexit 0", outputOf(start.argv(), start.environment()));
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
        return outputOf(start.argv(), start.environment());
    }

    /** {@code script} behind the mounts of {@code fence}, for what no install of JClaw's own shows. */
    private static String behind(MainFence fence, Path attachSocket, List<String> services, String script) throws Exception {
        var folders = HarnessSandbox.foldersKeptInPlace(List.of(), fence, attachSocket, services, UID);
        return outputOf(HarnessSandbox.mainFenceLinuxArgv(List.of("/bin/sh", "-c", script), fence, attachSocket,
                HarnessSandbox.runsAsRoot(), services, List.of(), folders), SubprocessEnv.filteredHostEnv());
    }

    private static String unfenced(String script) throws Exception {
        return outputOf(List.of("/bin/sh", "-c", script), SubprocessEnv.filteredHostEnv());
    }

    private static Process started(FencedStart start) throws IOException {
        return builder(start.argv(), start.environment()).start();
    }

    private static String outputOf(List<String> argv, Map<String, String> environment) throws Exception {
        var process = builder(argv, environment).start();
        process.getOutputStream().close();
        var out = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        return out + "exit " + process.waitFor();
    }

    private static ProcessBuilder builder(List<String> argv, Map<String, String> environment) {
        var builder = new ProcessBuilder(new ArrayList<>(argv)).redirectErrorStream(true).directory(new File("/"));
        SubprocessEnv.apply(builder, environment);
        return builder;
    }

    private static void assumeWorkingSandbox() {
        var availability = HarnessSandbox.availability();
        assumeTrue(availability.available(), "no working sandbox here: " + availability.reason());
    }
}
