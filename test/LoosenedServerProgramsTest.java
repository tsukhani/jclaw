import mcp.LoosenedServerPrograms;
import mcp.LoosenedServerPrograms.Host;
import mcp.LoosenedServerPrograms.Start;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import tools.HarnessSandbox;
import tools.HarnessSandbox.LockedPath;
import tools.HarnessSandbox.LockedPath.Shape;
import tools.HarnessSandbox.ProgramLock;
import utils.SandboxHiddenRoots;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

/**
 * JF-731: what a loosened stdio MCP server's start runs, as {@link LoosenedServerPrograms#lockFor} finds it in a tree of
 * the test's own, with a home folder of its own: the program and each interpreter its {@code #!} line names with the
 * installation above their {@code bin} folder, the link that named each, the same name in every {@code PATH} folder
 * ahead, each argument naming a file, and npm's and uv's caches and configuration for their runners.
 */
class LoosenedServerProgramsTest extends UnitTest {

    private Path root;
    private Path home;

    @BeforeEach
    void setUp() throws IOException {
        root = SandboxHiddenRoots.canonical(Files.createTempDirectory("jf731-lock-"));
        home = Files.createDirectories(root.resolve("home"));
    }

    @AfterEach
    void tearDown() throws IOException {
        try (var walk = Files.walk(root)) {
            for (var p : walk.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
        }
    }

    private Host host() {
        return new Host(home, "/nonexistent-jf731", root);
    }

    private static Path executable(Path file, String text) throws IOException {
        Files.createDirectories(file.getParent());
        Files.writeString(file, text);
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rwxr-xr-x"));
        return file;
    }

    private static LockedPath present(Path path) {
        return new LockedPath(path, Shape.PRESENT);
    }

    /** The fence {@code McpServerFenceTest} pins, the shape {@code MainFence.current} gives an install. */
    private static final HarnessSandbox.MainFence FENCE = new HarnessSandbox.MainFence(
            List.of(Path.of("/srv/jclaw"), Path.of("/opt/play1"), Path.of("/home/op/.gradle")),
            Path.of("/srv/jclaw/workspace"),
            List.of(Path.of("/srv/jclaw/data"), Path.of("/srv/jclaw/certs"), Path.of("/srv/jclaw/logs")),
            List.of(Path.of("/srv/jclaw/data/backups")), 4242L);

    /** One locked path of each shape, one in the workspaces, and pinned folders inside and outside them. */
    private static final ProgramLock SAMPLE = new ProgramLock(List.of(
            new LockedPath(Path.of("/home/op/.nvm/versions/node/v24"), Shape.PRESENT),
            new LockedPath(Path.of("/home/op/bin/server.js"), Shape.LINK),
            new LockedPath(Path.of("/home/op/.local/bin/npx"), Shape.MISSING_FILE),
            new LockedPath(Path.of("/home/op/.npm"), Shape.MISSING_FOLDER),
            new LockedPath(Path.of("/srv/jclaw/workspace/main/server.js"), Shape.PRESENT)),
            List.of(Path.of("/home/op/.local"), Path.of("/home/op/.local/bin"), Path.of("/srv/jclaw/workspace/main")),
            true);

    private ProgramLock lock(String command, List<String> args, Map<String, String> env) {
        return LoosenedServerPrograms.lockFor(List.of(new Start(command, args, env, false)), host());
    }

    /** The pinned folders inside this test's tree: those above it depend on the host's temp folder. */
    private List<Path> pinnedHere(ProgramLock lock) {
        return lock.pinned().stream().filter(p -> p.startsWith(root)).toList();
    }

    /**
     * {@code npx} as nvm installs it: a link in the node installation's {@code bin} to npm's script, whose {@code #!}
     * line has {@code env} find {@code node}. The node installation holds npm, so it is locked whole; the names are
     * refused in the empty folder ahead; npm's cache and configuration are locked though neither exists yet.
     */
    @Test
    void anNpxServerLocksTheNodeInstallationItsEnvTheNamesAheadAndNpmsFiles() throws IOException {
        var ahead = Files.createDirectories(root.resolve("ahead"));
        var node = root.resolve("node");
        executable(node.resolve("bin/node"), "\u007fELF");
        var npxScript = executable(node.resolve("lib/node_modules/npm/bin/npx-cli.js"),
                "#!" + root.resolve("sys/bin/env") + " node\nrequire('../lib/cli.js')\n");
        Files.createSymbolicLink(node.resolve("bin/npx"), npxScript);
        var env = executable(root.resolve("sys/bin/env"), "\u007fELF");

        var lock = lock("npx", List.of("-y", "cowsay@1.6.0"), Map.of("PATH", ahead + ":" + node.resolve("bin")));

        assertEquals(List.of(new LockedPath(ahead.resolve("npx"), Shape.MISSING_FILE), present(root.resolve("sys")),
                        new LockedPath(ahead.resolve("node"), Shape.MISSING_FILE), present(node),
                        new LockedPath(home.resolve(".npm"), Shape.MISSING_FOLDER),
                        new LockedPath(home.resolve(".npmrc"), Shape.MISSING_FILE)),
                lock.locked());
        assertTrue(lock.covers(npxScript) && lock.covers(env), "npm's script and env lie in what is locked");
        assertEquals(List.of(root, ahead, home), pinnedHere(lock));
        assertTrue(lock.ownCaches());
    }

    /** {@code uvx} from its own installation: that, and uv's cache, tools and Pythons, and configuration. */
    @Test
    void aUvxServerLocksUvsInstallationCachesDataAndConfiguration() throws IOException {
        var uv = root.resolve("uv");
        executable(uv.resolve("bin/uvx"), "\u007fELF");

        var lock = lock("uvx", List.of("workspace-mcp", "--tool-tier", "complete"), Map.of("PATH", uv.resolve("bin").toString()));

        assertEquals(List.of(present(uv), new LockedPath(home.resolve(".cache/uv"), Shape.MISSING_FOLDER),
                        new LockedPath(home.resolve(".local/share/uv"), Shape.MISSING_FOLDER),
                        new LockedPath(home.resolve(".config/uv"), Shape.MISSING_FOLDER)),
                lock.locked());
        assertEquals(List.of(root, home, home.resolve(".cache"), home.resolve(".config"), home.resolve(".local"),
                home.resolve(".local/share")), pinnedHere(lock), "each folder above a lock, made or not");
        assertTrue(lock.ownCaches());
    }

    /** The server's own settings move uv's and npm's files, and the lock follows them. */
    @Test
    void theRunnersFilesAreLockedWhereTheServersEnvironmentPutsThem() throws IOException {
        var uv = root.resolve("uv");
        executable(uv.resolve("bin/uv"), "\u007fELF");
        var cache = Files.createDirectories(root.resolve("uv-cache"));
        var settings = Map.of("PATH", uv.resolve("bin").toString(), "UV_CACHE_DIR", cache.toString(),
                "XDG_DATA_HOME", root.resolve("data").toString(), "XDG_CONFIG_HOME", root.resolve("config").toString(),
                "UV_TOOL_DIR", root.resolve("tools").toString());

        assertEquals(List.of(present(uv), present(cache), new LockedPath(root.resolve("tools"), Shape.MISSING_FOLDER),
                        new LockedPath(root.resolve("data/uv"), Shape.MISSING_FOLDER),
                        new LockedPath(root.resolve("config/uv"), Shape.MISSING_FOLDER)),
                lock("uv", List.of("tool", "run", "x"), settings).locked());

        var npm = Files.createDirectories(root.resolve("npm-cache"));
        var npmrc = Files.writeString(root.resolve("npmrc"), "");
        executable(root.resolve("n/bin/npm"), "\u007fELF");
        assertEquals(List.of(present(root.resolve("n")), present(npm), present(npmrc)),
                lock("npm", List.of("exec", "x"), Map.of("PATH", root.resolve("n/bin").toString(),
                        "npm_config_cache", npm.toString(), "npm_config_userconfig", npmrc.toString())).locked());
    }

    /**
     * A script the command names directly, the interpreter its {@code #!} line names, and each argument naming a file,
     * a {@code --name=value} one included: never a folder, which holds what the server works on, nor a word that names
     * nothing.
     */
    @Test
    void aScriptItsInterpreterAndEachFileArgumentAreLocked() throws IOException {
        var interpreter = executable(root.resolve("python/bin/python3"), "\u007fELF");
        var script = executable(root.resolve("srv/server.py"), "#!" + interpreter + " -u\nprint('serving')\n");
        var config = Files.writeString(root.resolve("srv/config.json"), "{}");
        var data = Files.writeString(root.resolve("srv/data.db"), "");
        var work = Files.createDirectories(root.resolve("work"));
        var relative = Files.writeString(root.resolve("relative.txt"), "");

        var lock = lock(script.toString(), List.of(config.toString(), "--db=" + data, work.toString(), "relative.txt",
                "missing.txt", "-y"), Map.of());

        assertEquals(List.of(present(script), present(root.resolve("python")), present(config), present(data),
                present(relative)), lock.locked());
        assertFalse(lock.ownCaches(), "neither npm's runner nor uv's");
    }

    /** A link an argument names is locked with what it leads to, since a new link there would start something else. */
    @Test
    void aLinkAndItsTargetAreBothLocked() throws IOException {
        var target = Files.writeString(Files.createDirectories(root.resolve("real")).resolve("server.js"), "");
        var link = Files.createSymbolicLink(Files.createDirectories(root.resolve("links")).resolve("server.js"), target);
        executable(root.resolve("node/bin/node"), "\u007fELF");

        var lock = lock("node", List.of(link.toString()), Map.of("PATH", root.resolve("node/bin").toString()));

        assertEquals(List.of(present(root.resolve("node")), new LockedPath(link, Shape.LINK), present(target)),
                lock.locked());
    }

    /**
     * A program directly in a {@code bin} folder many programs share locks only its own file: in {@code ~/.local}, which
     * {@code uv tool install} and {@code pipx} fill, and in the home folder itself.
     */
    @Test
    void aProgramInASharedFolderLocksOnlyItsOwnFile() throws IOException {
        var local = executable(home.resolve(".local/bin/workspace-mcp"), "\u007fELF");
        var own = executable(home.resolve("bin/tool"), "\u007fELF");

        assertEquals(List.of(present(local)), lock(local.toString(), List.of(), Map.of()).locked());
        assertEquals(List.of(present(own)), lock(own.toString(), List.of(), Map.of()).locked());
    }

    /** A name already in a folder ahead, but not executable, is locked as it is, so it cannot be made so. */
    @Test
    void aNameAheadThatIsNoProgramIsLockedAsItIs() throws IOException {
        var ahead = Files.createDirectories(root.resolve("ahead"));
        var plain = Files.writeString(ahead.resolve("tool"), "not a program");
        var tool = executable(root.resolve("bin/tool"), "\u007fELF");

        assertEquals(List.of(present(plain), present(tool)),
                lock("tool", List.of(), Map.of("PATH", ahead + ":" + root.resolve("bin"))).locked());
    }

    /** A name found nowhere is refused in every folder, so the next start cannot find one the command left. */
    @Test
    void aNameFoundNowhereIsRefusedInEveryFolderOnThePath() throws IOException {
        var one = Files.createDirectories(root.resolve("one"));
        var two = Files.createDirectories(root.resolve("two"));

        assertEquals(List.of(new LockedPath(one.resolve("absent"), Shape.MISSING_FILE),
                        new LockedPath(two.resolve("absent"), Shape.MISSING_FILE)),
                lock("absent", List.of(), Map.of("PATH", one + ":" + two)).locked());
    }

    /** A server run unfenced has the JDK find its command through JClaw's own {@code PATH} too. */
    @Test
    void anUnfencedServersCommandIsFoundThroughJclawsPathToo() throws IOException {
        executable(root.resolve("server-path/bin/tool"), "\u007fELF");
        executable(root.resolve("jclaw-path/bin/tool"), "\u007fELF");
        var both = new Host(home, root.resolve("jclaw-path/bin").toString(), root);
        var env = Map.of("PATH", root.resolve("server-path/bin").toString());

        assertEquals(List.of(present(root.resolve("server-path"))),
                LoosenedServerPrograms.lockFor(List.of(new Start("tool", List.of(), env, false)), both).locked());
        assertEquals(List.of(present(root.resolve("server-path")), present(root.resolve("jclaw-path"))),
                LoosenedServerPrograms.lockFor(List.of(new Start("tool", List.of(), env, true)), both).locked());
    }

    /** The home folder, and every folder holding it, is never locked, whatever a setting points at. */
    @Test
    void theHomeFolderIsNeverLocked() throws IOException {
        executable(root.resolve("n/bin/npx"), "\u007fELF");

        for (var cache : List.of(home, root)) {
            assertEquals(List.of(present(root.resolve("n")), new LockedPath(home.resolve(".npmrc"), Shape.MISSING_FILE)),
                    lock("npx", List.of(), Map.of("PATH", root.resolve("n/bin").toString(), "npm_config_cache",
                            cache.toString())).locked(), cache.toString());
        }
    }

    /** No loosened server, no lock. */
    @Test
    void noLoosenedServerLocksNothing() {
        assertEquals(ProgramLock.NONE, LoosenedServerPrograms.lockFor(List.of(), host()));
    }

    /**
     * The fence keeps a lock off its own paths: one holding the workspaces or the program files, which it would make
     * read-only, or on Linux, bound from the host, show again; one in a hidden folder; and one in the program files
     * outside the workspaces, already read-only. A pinned folder that is a path of its own is a mount already.
     */
    @Test
    void theFenceKeepsALockOffItsOwnPaths() {
        var fence = new HarnessSandbox.MainFence(List.of(Path.of("/srv/jclaw")), Path.of("/srv/jclaw/workspace"),
                List.of(Path.of("/srv/jclaw/data")), List.of(Path.of("/srv/jclaw/data/backups")), 4242L);
        var lock = new ProgramLock(List.of(present(Path.of("/srv")), present(Path.of("/srv/jclaw/data/x.js")),
                present(Path.of("/srv/jclaw/conf/x.js")), present(Path.of("/srv/jclaw/workspace/main/x.js")),
                present(Path.of("/home/op/.cache/uv"))),
                List.of(Path.of("/srv/jclaw"), Path.of("/srv/jclaw/conf"), Path.of("/srv/jclaw/data/y"),
                        Path.of("/srv/jclaw/workspace"), Path.of("/srv/jclaw/workspace/main"), Path.of("/home/op/.cache")),
                true);

        assertEquals(new ProgramLock(List.of(present(Path.of("/srv/jclaw/workspace/main/x.js")),
                        present(Path.of("/home/op/.cache/uv"))),
                        List.of(Path.of("/srv/jclaw/workspace/main"), Path.of("/home/op/.cache")), true),
                fence.withPrograms(lock).programs());
    }

    /**
     * On macOS each locked path refuses every write and a hard link, and each pinned folder its renaming, removal and
     * making, after the workspaces' write grant, which would otherwise reopen one inside them.
     */
    @Test
    void theMacProfileLocksEachPathAndPinsEachFolderAfterTheWorkspacesGrant() {
        assertEquals("""
                (version 1)
                (allow default)
                (deny file-write* (subpath "/srv/jclaw"))
                (deny file-write* (subpath "/opt/play1"))
                (deny file-write* (subpath "/home/op/.gradle"))
                (allow file-write* (subpath "/srv/jclaw/workspace"))
                (deny file-read* file-write* (subpath "/srv/jclaw/data"))
                (deny file-read* file-write* (subpath "/srv/jclaw/certs"))
                (deny file-read* file-write* (subpath "/srv/jclaw/logs"))
                (allow file-read* (subpath "/srv/jclaw/data/backups"))
                (deny file-write* file-link (subpath "/home/op/.nvm/versions/node/v24"))
                (deny file-write* file-link (subpath "/home/op/bin/server.js"))
                (deny file-write* file-link (subpath "/home/op/.local/bin/npx"))
                (deny file-write* file-link (subpath "/home/op/.npm"))
                (deny file-write* file-link (subpath "/srv/jclaw/workspace/main/server.js"))
                (deny file-write-create file-write-unlink (literal "/home/op/.local"))
                (deny file-write-create file-write-unlink (literal "/home/op/.local/bin"))
                (deny file-write-create file-write-unlink (literal "/srv/jclaw/workspace/main"))
                (deny file-read* file-write* file-link network-outbound (regex #"^/private/tmp/tmux-[0-9]+(/|$)") (regex #"^/private/tmp/screens(/|$)") (regex #"/\\.screen(/|$)"))
                (deny file-read* file-write* file-link network-outbound (require-all (regex #"/jclaw-fence-[^/]+(/|$)") (require-any (require-not (subpath "/private/var/t/jclaw-fence-4242-0123abcd")) (regex #"/jclaw-fence-[^/]+/(.+/)?jclaw-fence-[^/]+(/|$)"))))
                (deny lsopen)
                (deny appleevent-send)
                (allow process-exec (literal "/bin/ps") (with no-sandbox))
                (allow process-exec (literal "/usr/bin/top") (with no-sandbox))
                (deny network-outbound file-write* file-link (regex #"/\\.java_pid4242$"))
                """, HarnessSandbox.mainFenceMacosProfile(FENCE.withPrograms(SAMPLE),
                Path.of("/private/var/t/jclaw-fence-4242-0123abcd")));
    }

    /**
     * On Linux each pinned folder is bound onto itself, the kernel renaming and removing no mount point: one outside
     * the workspaces right after the root bind, one inside right after theirs, since a later bind of a folder above
     * would hide it. Each locked path is bound read-only last but for the X cookies and the attach socket: a missing
     * file as an empty one, a missing folder as an empty tmpfs, and a link not at all, since a mount lands where it leads.
     */
    @Test
    void theLinuxArgvPinsFoldersBeforeTheBindsAboveThemAndLocksPathsLast() {
        assertEquals(List.of("bwrap", "--unshare-user", "--dev-bind", "/", "/",
                        "--dir", "/home/op/.local", "--bind", "/home/op/.local", "/home/op/.local",
                        "--dir", "/home/op/.local/bin", "--bind", "/home/op/.local/bin", "/home/op/.local/bin",
                        "--ro-bind-try", "/srv/jclaw", "/srv/jclaw",
                        "--ro-bind-try", "/opt/play1", "/opt/play1",
                        "--ro-bind-try", "/home/op/.gradle", "/home/op/.gradle",
                        "--bind", "/srv/jclaw/workspace", "/srv/jclaw/workspace",
                        "--dir", "/srv/jclaw/workspace/main", "--bind", "/srv/jclaw/workspace/main",
                        "/srv/jclaw/workspace/main",
                        "--tmpfs", "/srv/jclaw/data", "--tmpfs", "/srv/jclaw/certs", "--tmpfs", "/srv/jclaw/logs",
                        "--ro-bind", "/srv/jclaw/data/backups", "/srv/jclaw/data/backups",
                        "--ro-bind", "/home/op/.nvm/versions/node/v24", "/home/op/.nvm/versions/node/v24",
                        "--ro-bind", "/dev/null", "/home/op/.local/bin/npx",
                        "--tmpfs", "/home/op/.npm", "--remount-ro", "/home/op/.npm",
                        "--ro-bind", "/srv/jclaw/workspace/main/server.js", "/srv/jclaw/workspace/main/server.js",
                        "--ro-bind", "/dev/null", "/home/op/.Xauthority",
                        "--ro-bind", "/dev/null", "/tmp/.java_pid4242", "true"),
                HarnessSandbox.mainFenceLinuxArgv(List.of("true"), FENCE.withPrograms(SAMPLE),
                        Path.of("/tmp/.java_pid4242"), false, List.of(), List.of(Path.of("/home/op/.Xauthority"))));
    }

    /** With nothing locked the fence is the one it was before JF-731, on both hosts. */
    @Test
    void anEmptyLockChangesNeitherTheProfileNorTheArgv() {
        var tmux = Path.of("/private/var/t/jclaw-fence-4242-0123abcd");
        assertEquals(HarnessSandbox.mainFenceMacosProfile(FENCE, tmux),
                HarnessSandbox.mainFenceMacosProfile(FENCE.withPrograms(ProgramLock.NONE), tmux));
        assertEquals(HarnessSandbox.mainFenceLinuxArgv(List.of("true"), FENCE, null, false, List.of(), List.of()),
                HarnessSandbox.mainFenceLinuxArgv(List.of("true"), FENCE.withPrograms(ProgramLock.NONE), null, false,
                        List.of(), List.of()));
    }
}
