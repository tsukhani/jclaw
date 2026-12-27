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

    @BeforeEach
    void setUp() throws IOException {
        root = SandboxHiddenRoots.canonical(Path.of("/var/tmp")).resolve("jf1572-" + UUID.randomUUID());
        projects = root.resolve("projects");
        install = projects.resolve("jclaw");
        for (var name : List.of("data", "certs", "logs", "workspace", ".git")) Files.createDirectories(install.resolve(name));
        Files.writeString(install.resolve("data/notes.txt"), "hidden\n");
        Files.writeString(Files.createDirectories(projects.resolve("other")).resolve("file.txt"), "of the user\n");
        checkout = Play.applicationPath;
    }

    @AfterEach
    void tearDown() throws IOException {
        Play.applicationPath = checkout;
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
        assertEquals(aboveRoot(root, projects, root.resolve("src")), HarnessSandbox.foldersKeptInPlace(List.of(), main, UID));

        var codingRun = new MainFence(List.of(), install.resolve("workspace"),
                List.of(install.resolve("data"), install.resolve("logs")), List.of(), 4242);
        assertEquals(aboveRoot(root, projects, install), HarnessSandbox.foldersKeptInPlace(List.of(), codingRun, UID));
    }

    @Test
    void aFolderInsideAHiddenOrAReadOnlyOneNeedsNoKeepingButOneInTheWorkspacesDoes() throws IOException {
        var workspaces = Files.createDirectories(root.resolve("agents/workspace"));
        var kept = Files.createDirectories(workspaces.resolve("moved/kept"));
        var fence = new MainFence(List.of(install), workspaces,
                List.of(install.resolve("data"), Files.createDirectories(install.resolve("data/a/b")),
                        Files.createDirectories(install.resolve("lib/c/d")), kept), List.of(), 4242);

        assertEquals(aboveRoot(root, projects, workspaces.getParent(), kept.getParent()),
                HarnessSandbox.foldersKeptInPlace(List.of(), fence, UID));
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
                    HarnessSandbox.foldersKeptInPlace(List.of(), fence, UID));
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
                HarnessSandbox.foldersKeptInPlace(List.of(session.resolve("Xauthority")), fence, UID));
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
    void aFolderAboveACookieAloneIsStillBoundOverItselfBehindTheCheck() {
        var cookie = Path.of("/home/op/dev/session/Xauthority");
        var argv = argv(List.of(cookie), List.of(Path.of("/home/op/dev"), cookie.getParent()));

        assertEquals(1, Collections.frequency(argv, LockedMountCheck.MOUNTS), "one check goes ahead of the command");
        assertEquals(List.of("--dev-bind", "/", "/", "--dev-bind-try", "/home/op/dev/session", "/home/op/dev/session",
                "--ro-bind-try"), argv.subList(2, 9), "only the cookie's own folder is bound over itself");
    }

    // ===== real runs, on Linux =====

    private static final String READS = "cat %s 2>/dev/null || echo unread";

    /** The Main Agent's commands, a stdio MCP server, and a coding run no sandbox key confines. */
    @Test
    @EnabledOnOs(OS.LINUX)
    void aFencedCommandMovesNoFolderAboveTheInstall() throws Exception {
        assumeWorkingSandbox();
        var moved = root.resolve("moved");
        for (var fence : Fence.values()) {
            for (var folder : fence == Fence.CODING_RUN ? List.of(projects, install) : List.of(projects)) {
                var moves = "mv %s %s 2>/dev/null && echo moved || echo kept".formatted(folder, moved);
                assertEquals("kept\nexit 0", fenced(fence, moves), fence + ", " + folder);
                assertTrue(Files.isDirectory(install) && Files.notExists(moved), fence + " left the install where it was");
                assertEquals("unread\nexit 0", fenced(fence, READS.formatted(install.resolve("data/notes.txt"))), fence + "");

                assertEquals("moved\nexit 0", outputOf(List.of("/bin/sh", "-c", moves), SubprocessEnv.filteredHostEnv()),
                        "with no fence the same command moves it");
                Files.move(moved, folder);
            }
        }
    }

    /**
     * In a mount namespace of its own, which a command may make where the host lets it, it leaves out every mount but
     * those below the folder above the kept one, and the folder still stays.
     */
    @Test
    @EnabledOnOs(OS.LINUX)
    void aFencedCommandMovesNoneInAMountNamespaceOfItsOwnEither() throws Exception {
        assumeWorkingSandbox();
        Files.createDirectory(root.resolve("old"));
        // The bare system calls: unshare(1) maps no root in the fence, and not every distribution ships pivot_root(8).
        var script = Files.writeString(root.resolve("alone.pl"), """
                my ($unshare, $mount, $pivot, $umount) = $ARGV[0] eq "aarch64" ? (97, 40, 41, 39) : (272, 165, 155, 166);
                my ($top, $root, $here, $old) = ("/", $ARGV[1], ".", "old");
                sub call { syscall($_[0], @_[1 .. $#_]) == 0 or die "$!\n" }
                call($unshare, 0x10020000);
                call($mount, $top, $top, 0, 0x44000, 0);
                call($mount, $root, $root, 0, 0x5000, 0);
                chdir($root) or die;
                call($pivot, $here, $old);
                chdir("/") or die;
                call($umount, $old, 2);
                print -e "/usr" ? "" : "alone\n", rename("projects", "moved") ? "moved" : $!, "\n";
                """);
        var command = "perl %s %s %s".formatted(script, System.getProperty("os.arch"), root);

        var unfenced = outputOf(List.of("/bin/sh", "-c", command), SubprocessEnv.filteredHostEnv());
        assumeTrue(unfenced.equals("alone\nmoved\nexit 0"), "no mount namespace of its own to be had here: " + unfenced);
        Files.move(root.resolve("moved"), projects);

        assertEquals("alone\nDevice or resource busy\nexit 0", fenced(Fence.MAIN, command));
        assertTrue(Files.isDirectory(install));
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
