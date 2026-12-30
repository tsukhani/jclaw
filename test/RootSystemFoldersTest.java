import models.Agent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import play.test.UnitTest;
import services.UpgradeService;
import services.WorkspaceFiles;
import tools.HarnessSandbox;
import tools.HarnessSandbox.FencedStart;
import tools.HarnessSandbox.LockedPath;
import tools.HarnessSandbox.MainFence;
import tools.HarnessSandbox.ProgramLock;
import utils.ErrorTemplate;
import utils.SandboxHiddenRoots;
import utils.SubprocessEnv;
import utils.ToolErrorTemplates;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * JF-1664, JF-1744: where JClaw runs as root in a container, as in its Docker image, the Main Agent's commands, its file
 * tool, a stdio MCP server and a coding run read the system's folders and change nothing in them, nor the links to them in
 * {@code /}. On a machine of its own nothing is closed, root or not.
 */
class RootSystemFoldersTest extends UnitTest {

    private static final String PROBE = "jf1664-probe";

    private Path root;

    @BeforeEach
    void setUp() throws IOException {
        ShellSandboxDefaults.reset();
        root = SandboxHiddenRoots.canonical(Path.of("/var/tmp")).resolve("jf1664-" + UUID.randomUUID());
        Files.createDirectories(root);
    }

    @AfterEach
    void tearDown() throws IOException {
        ShellSandboxDefaults.reset();
        try (var files = Files.walk(root)) {
            for (var p : files.sorted(Comparator.reverseOrder()).toList()) Files.delete(p);
        }
    }

    // ===== which folders stay open, on any host =====

    @Test
    void everyFolderBesideTheSystemsStaysOpenAndNoLinkOrFileDoes() throws IOException {
        for (var name : List.of("bin", "boot", "etc", "lib32", "lib64", "libx32", "opt", "sbin", "usr/lib", "var/tmp", "var/lib",
                "app", "dev", "home/op", "media", "proc", "root", "tmp")) {
            Files.createDirectories(root.resolve(name));
        }
        Files.createSymbolicLink(root.resolve("lib"), Path.of("usr/lib"));
        Files.createSymbolicLink(root.resolve("link"), Path.of("usr"));
        Files.writeString(root.resolve("file"), "");

        assertEquals(below(root, "app", "dev", "home", "media", "proc", "root", "tmp"),
                MainFence.openBesideSystem(root, List.of()));
    }

    /** The home folder or the temp folder may lie in a system one, but never opens the whole of it. */
    @Test
    void aFolderJClawNeedsInsideASystemOneIsOpenedAndASystemFolderItselfIsNot() throws IOException {
        for (var name : List.of("home/op", "var/tmp", "var/lib/op")) Files.createDirectories(root.resolve(name));
        var inside = Stream.of("var/tmp", "home/op", "var/lib/op", "var/lib/op", "var", "usr/missing")
                .map(name -> root.resolve(name).toString());
        var needed = Stream.concat(inside, Stream.of(root.toString(), root.getParent().toString(), "", "home/op")).toList();

        assertEquals(below(root, "home", "var/lib/op", "var/tmp"), MainFence.openBesideSystem(root, needed));
    }

    @Test
    void aFenceThatCannotListTheTopFolderRefusesTheRun() {
        var missing = root.resolve("missing");

        var refused = assertThrows(HarnessSandbox.SandboxUnavailableException.class,
                () -> MainFence.openBesideSystem(missing, List.of()));
        assertEquals("the fence cannot list %s: java.nio.file.NoSuchFileException: %s".formatted(missing, missing),
                refused.getMessage());
    }

    // ===== bwrap's arguments, on any host =====

    private static final List<Path> OPEN = Stream.of("/dev", "/home", "/proc", "/tmp", "/var/tmp").map(Path::of).toList();

    private static MainFence sampleFence() {
        return new MainFence(List.of(Path.of("/opt/jclaw")), Path.of("/opt/jclaw/workspace"),
                List.of(Path.of("/opt/jclaw/data")), List.of(), 4242).withOpenAsRoot(OPEN);
    }

    private static final List<String> SAMPLE_START = List.of("bwrap", "--unshare-user", "--cap-drop", "ALL",
            "--ro-bind", "/", "/",
            "--dev-bind-try", "/dev", "/dev",
            "--dev-bind-try", "/home", "/home",
            "--dev-bind-try", "/proc", "/proc",
            "--dev-bind-try", "/tmp", "/tmp",
            "--dev-bind-try", "/var/tmp", "/var/tmp");

    private static final List<String> SAMPLE_OWN = List.of(
            "--ro-bind-try", "/opt/jclaw", "/opt/jclaw",
            "--bind", "/opt/jclaw/workspace", "/opt/jclaw/workspace",
            "--tmpfs", "/opt/jclaw/data");

    @Test
    void theDiskIsReadOnlyAndTheOpenFoldersAreBoundOverItAheadOfTheFencesOwnMounts() {
        assertEquals(concat(SAMPLE_START, SAMPLE_OWN, List.of("true")), HarnessSandbox.mainFenceLinuxArgv(List.of("true"),
                sampleFence(), null, true, List.of(), List.of(), List.of()));
    }

    /**
     * A display's cookie may be named by any process, a fenced command's own included: bound over itself from the host, a
     * system folder above it would be writable again.
     */
    @Test
    void aSystemFolderAboveACookieIsNotBoundOverItselfAndOneInTheHomeFolderIs() {
        var cookies = List.of(Path.of("/usr/share/x/cookie"), Path.of("/home/op/cookie"));

        assertEquals(concat(SAMPLE_START, List.of("--dev-bind-try", "/home/op", "/home/op"), SAMPLE_OWN,
                        List.of("--ro-bind", "/dev/null", "/usr/share/x/cookie", "--ro-bind", "/dev/null", "/home/op/cookie", "true")),
                MountCheckFixture.withoutCheck(HarnessSandbox.mainFenceLinuxArgv(List.of("true"), sampleFence(), null, true,
                        List.of(), cookies, Stream.of("/opt", "/usr", "/usr/share", "/usr/share/x", "/home/op").map(Path::of)
                                .toList())));
    }

    /** bwrap can make no mount point in a read-only folder, and a pin's bind would open it. */
    @Test
    void aLockedProgramInASystemFolderNeedsNoMountButStaysLockedForACodingRun() {
        var lock = new ProgramLock(List.of(new LockedPath(Path.of("/usr/local/bin/uvx"), LockedPath.Shape.PRESENT),
                new LockedPath(Path.of("/usr/local/bin/npx"), LockedPath.Shape.MISSING_FILE),
                new LockedPath(Path.of("/home/op/bin/server"), LockedPath.Shape.PRESENT)),
                List.of(Path.of("/usr/local"), Path.of("/usr/local/bin"), Path.of("/home/op"), Path.of("/home/op/bin")), false);
        var fence = sampleFence().withPrograms(lock);

        assertEquals(lock, fence.programs(), "the lock itself is unchanged: another fence takes the same one");
        assertEquals(concat(SAMPLE_START, List.of("--bind", "/home/op", "/home/op", "--bind", "/home/op/bin", "/home/op/bin",
                        "--ro-bind", "/home/op/bin/server", "/home/op/bin/server"), SAMPLE_OWN, List.of("true")),
                MountCheckFixture.withoutCheck(HarnessSandbox.mainFenceLinuxArgv(List.of("true"), fence, null, true, List.of(),
                        List.of(), List.of())));
    }

    @Test
    void onlyRootInALinuxContainerClosesTheSystem() {
        for (var asRoot : List.of(true, false)) {
            for (var linux : List.of(true, false)) {
                for (var container : List.of(true, false)) {
                    assertEquals(asRoot && linux && container, MainFence.keepsSystem(asRoot, linux, container),
                            "root %s, Linux %s, container %s".formatted(asRoot, linux, container));
                }
            }
        }
    }

    @Test
    void thisHostsFencesCloseTheSystemAlikeForTheMainAgentAndACodingRun() {
        var workspaces = WorkspaceFiles.workspaceRoot().toFile();
        var open = MainFence.current(workspaces).openAsRoot();

        assertEquals(open, MainFence.codingRun(workspaces).openAsRoot());
        if (HarnessSandbox.runsAsRoot() && OS.LINUX.isCurrentOs() && UpgradeService.isContainer()) {
            assertTrue(open.containsAll(List.of(Path.of("/dev"), Path.of("/proc"), Path.of("/tmp"), Path.of("/var/tmp"))),
                    open.toString());
        } else {
            assertEquals(List.of(), open);
        }
    }

    // ===== a coding run, on any host =====

    @Test
    void aCodingRunWhoseFolderTheContainerKeepsReadOnlyIsRefusedAndAnyOtherIsNot() {
        var fence = new MainFence(List.of(Path.of("/jclaw")), Path.of("/jclaw/workspace"), List.of(), List.of(), 4242)
                .withOpenAsRoot(Stream.concat(OPEN.stream(), Stream.of(Path.of("/jclaw"), Path.of("/media"))).toList());

        for (var closed : List.of("/opt/projects/run", "/usr", "/", "/jclaw", "/jclaw/coding/run")) {
            assertEquals("a coding run cannot write in %s, which JClaw keeps read-only in a container; in Settings, Coding, set"
                    .formatted(closed) + " acp.workdir to a folder in the home folder or in one mounted at the top level, such as"
                    + " /media, or clear it to use the agent's workspace", fence.runFolderRejection(Path.of(closed)));
        }
        for (var open : List.of("/home/op/run", "/media/run", "/jclaw/workspace/main/coding/run", "/tmp/run")) {
            assertNull(fence.runFolderRejection(Path.of(open)), open);
        }
        assertNull(fence.withOpenAsRoot(List.of()).runFolderRejection(Path.of("/opt/projects/run")), "outside a container");
    }

    // ===== the file tool, on any host =====

    @Test
    void theFileToolReadsASystemFolderAndChangesNothingInIt() throws Exception {
        var system = Files.createDirectories(root.resolve("system"));
        var open = Files.createDirectories(root.resolve("open"));
        var file = Files.writeString(system.resolve("program"), "as it was");
        Files.createSymbolicLink(open.resolve("link"), system);
        var fence = new MainFence(List.of(), system.resolve("jclaw/workspace"), List.of(), List.of(), 4242)
                .withOpenAsRoot(List.of(open));

        assertEquals("allowed " + file, resolved(file, false, fence));
        assertEquals(refusal(file), resolved(file, true, fence));
        assertEquals(refusal(system.resolve("new")), resolved(system.resolve("new"), true, fence));
        assertEquals(refusal(open.resolve("link/program")), resolved(open.resolve("link/program"), true, fence));
        assertEquals("allowed " + open.resolve("new"), resolved(open.resolve("new"), true, fence));
        assertEquals("allowed " + system.resolve("jclaw/workspace/a/new"),
                resolved(system.resolve("jclaw/workspace/a/new"), true, fence));
        assertEquals("allowed " + file, resolved(file, true, fence.withOpenAsRoot(List.of())), "outside a container");
    }

    private static String refusal(Path path) {
        return "Error: '%s' is in a system folder, which the main agent may read but not change in a container."
                .formatted(path) + "\n\nWhat to check: JClaw runs in a container, whose programs, libraries and system"
                + " settings stay read-only. The workspace, the home folder and /tmp can be changed.";
    }

    private static String resolved(Path path, boolean mutating, MainFence fence) throws ReflectiveOperationException {
        var main = new Agent();
        main.name = "main";
        var resolve = Class.forName("tools.FsGlobalPaths").getDeclaredMethod("resolve", Agent.class, String.class, boolean.class,
                Supplier.class);
        resolve.setAccessible(true);
        var resolution = resolve.invoke(null, main, path.toString(), mutating, (Supplier<MainFence>) () -> fence);
        var error = part(resolution, "error");
        return error == null ? "allowed " + part(resolution, "target") : ToolErrorTemplates.render((ErrorTemplate) error);
    }

    private static Object part(Object resolution, String name) throws ReflectiveOperationException {
        var accessor = resolution.getClass().getDeclaredMethod(name);
        accessor.setAccessible(true);
        return accessor.invoke(resolution);
    }

    // ===== real commands on Linux =====

    /** As any user, with a folder of the test's own standing for the system. */
    @Test
    @EnabledOnOs(OS.LINUX)
    void onLinuxACommandChangesNothingOutsideTheOpenFolders() throws Exception {
        assumeWorkingSandbox();
        for (var name : List.of("system/bin", "system/other", "system/jclaw/data", "system/jclaw/workspace", "open")) {
            Files.createDirectories(root.resolve(name));
        }
        var system = root.resolve("system");
        Files.writeString(system.resolve("bin/sh"), "as it was");
        Files.writeString(system.resolve("jclaw/data/secret"), "secret");
        Files.createSymbolicLink(system.resolve("link"), Path.of("bin"));
        var cookie = Files.writeString(system.resolve("other/cookie"), "cookie");
        var fence = new MainFence(List.of(system.resolve("jclaw")), system.resolve("jclaw/workspace"),
                List.of(system.resolve("jclaw/data")), List.of(), 4242).withOpenAsRoot(Stream.of(Path.of("/dev"),
                Path.of("/proc"), Path.of("/sys"), Path.of("/tmp"), root.resolve("open")).toList());
        var script = """
                cd %s
                try() { if (eval "$2") 2>/dev/null; then echo "$1: done"; else echo "$1: refused"; fi; }
                try replace 'echo x > open/sh && mv -f open/sh system/bin/sh'
                try write 'echo x >> system/bin/sh'
                try add 'echo x > system/bin/new'
                try link 'ln -s ../open system/new && mv -Tf system/new system/link'
                try move 'mv system/bin system/moved'
                try 'write beside a cookie' 'echo x > system/other/new'
                try 'link out of it and write' 'ln system/bin/sh open/hard && echo x >> open/hard'
                try 'write in an open folder' 'echo x > open/new'
                try 'write in the workspace' 'echo x > system/jclaw/workspace/new'
                try 'use a device' 'echo x > /dev/null'
                echo "secret files: $(ls system/jclaw/data | wc -l)"
                """.formatted(root);

        var folders = HarnessSandbox.foldersKeptInPlace(List.of(cookie), fence, null, List.of(), HarnessSandbox.uid());
        var argv = HarnessSandbox.mainFenceLinuxArgv(List.of("/bin/sh", "-c", script), fence, null, HarnessSandbox.runsAsRoot(),
                List.of(), List.of(cookie), folders);

        assertEquals("""
                replace: refused
                write: refused
                add: refused
                link: refused
                move: refused
                write beside a cookie: refused
                link out of it and write: refused
                write in an open folder: done
                write in the workspace: done
                use a device: done
                secret files: 0
                exit 0""", FolderMoveScripts.outputOf(argv, SubprocessEnv.filteredHostEnv()));
        assertEquals("as it was", Files.readString(system.resolve("bin/sh")));
        assertEquals(Path.of("bin"), Files.readSymbolicLink(system.resolve("link")));
    }

    /** As root alone, which a container started for the purpose has; elsewhere root's own folders already refuse JClaw. */
    @Test
    @EnabledOnOs(OS.LINUX)
    void onLinuxAsRootInAContainerNoFenceLetsACommandChangeTheRealSystem() throws Exception {
        assumeWorkingSandbox();
        assumeTrue(HarnessSandbox.runsAsRoot(), "JClaw's user is not root here");
        assumeTrue(UpgradeService.isContainer(), "this is no container");
        var workspaces = WorkspaceFiles.workspaceRoot().toFile();
        var cookie = Files.writeString(Files.createDirectories(Path.of("/usr/local/share/" + PROBE)).resolve("cookie"), "x");
        var closed = List.of("/", "/etc", "/opt", "/usr/bin", "/usr/lib", "/usr/local/bin", "/usr/local/share", "/var/lib",
                cookie.getParent().toString());
        var open = List.of(System.getProperty("user.home"), "/tmp", "/var/tmp", "/srv", "/mnt",
                SandboxHiddenRoots.canonical(workspaces.toPath()).toString());
        var command = List.of("/bin/sh", "-c", "for f in " + Stream.concat(closed.stream(), open.stream())
                .collect(Collectors.joining(" ")) + "; do if (echo x > $f/" + PROBE + "-file) 2>/dev/null; then echo \"$f open\";"
                + " else echo \"$f closed\"; fi; done; if (echo x > /proc/$PPID/root/usr/bin/" + PROBE + ") 2>/dev/null;"
                + " then echo by another process; fi");
        var expected = Stream.concat(closed.stream().map(f -> f + " closed\n"), open.stream().map(f -> f + " open\n"))
                .collect(Collectors.joining("", "", "exit 0"));
        try {
            var environment = Map.of("XAUTHORITY", cookie.toString());
            assertEquals(expected, fenced(environment, () -> HarnessSandbox.wrapMainFence(command, workspaces,
                    SubprocessEnv.filteredHostEnv())), "the Main Agent's command");
            assertEquals(expected, fenced(environment, () -> HarnessSandbox.wrapMcpServer(command, workspaces, List.of(), false,
                    SubprocessEnv.filteredHostEnv())), "an MCP server");
            assertEquals(expected, fenced(environment, () -> HarnessSandbox.wrapCodingRunFence(command, workspaces,
                    SubprocessEnv.filteredHostEnv(), ProgramLock.NONE)), "a coding run");
        } finally {
            Files.deleteIfExists(cookie);
            for (var folder : Stream.concat(closed.stream(), open.stream()).toList()) {
                Files.deleteIfExists(Path.of(folder, PROBE + "-file"));
            }
            Files.deleteIfExists(Path.of("/usr/bin", PROBE));
            Files.deleteIfExists(cookie.getParent());
        }
    }

    private static String fenced(Map<String, String> display, Supplier<FencedStart> wrap) throws Exception {
        var start = HarnessSandbox.callWithDisplayEnvironmentForTest(display, System.getProperty("user.home"), null, wrap);
        return FolderMoveScripts.outputOf(start.argv(), start.environment());
    }

    private static void assumeWorkingSandbox() {
        var availability = HarnessSandbox.availability();
        assumeTrue(availability.available(), "no working sandbox here: " + availability.reason());
    }

    private static List<Path> below(Path top, String... names) {
        return Arrays.stream(names).map(top::resolve).toList();
    }

    @SafeVarargs
    private static List<String> concat(List<String>... parts) {
        return Arrays.stream(parts).flatMap(List::stream).toList();
    }
}
