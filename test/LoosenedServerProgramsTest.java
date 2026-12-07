import mcp.LoosenedServerPrograms;
import mcp.LoosenedServerPrograms.Host;
import mcp.LoosenedServerPrograms.Loosened;
import mcp.LoosenedServerPrograms.Shebang;
import mcp.LoosenedServerPrograms.Start;
import org.jspecify.annotations.Nullable;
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
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assumptions.assumeFalse;

/**
 * JF-731: what a loosened stdio MCP server's start runs, as {@link LoosenedServerPrograms#lockFor} finds it in a tree of
 * the test's own, with a home folder of its own: the program and each interpreter its {@code #!} line names with the
 * installation above their {@code bin} folder, the link that named each, the same name in every {@code PATH} folder
 * ahead, each argument naming a file, and npm's and uv's caches and configuration for their runners.
 */
class LoosenedServerProgramsTest extends UnitTest {

    /** The start of a compiled program: no {@code #!} line to follow. */
    private static final String ELF = "\u007fELF";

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

    /** The locked paths inside this test's tree, for the same reason. */
    private List<LockedPath> lockedHere(ProgramLock lock) {
        return lock.locked().stream().filter(l -> l.path().startsWith(root)).toList();
    }

    /** The locked paths directly in {@code folder}. */
    private static List<LockedPath> lockedIn(ProgramLock lock, Path folder) {
        return lock.locked().stream().filter(l -> folder.equals(l.path().getParent())).toList();
    }

    private static LockedPath missingFile(Path path) {
        return new LockedPath(path, Shape.MISSING_FILE);
    }

    private static LockedPath absent(Path path) {
        return new LockedPath(path, Shape.ABSENT);
    }

    /** npm's project files in {@code folder} where none is there. */
    private static List<LockedPath> npmProjectAbsent(Path folder) {
        return List.of(missingFile(folder.resolve(".npmrc")), absent(folder.resolve("package.json")),
                absent(folder.resolve("node_modules")));
    }

    /** uv's project files in {@code folder} where none is there. */
    private static List<LockedPath> uvProjectAbsent(Path folder) {
        return List.of(absent(folder.resolve("uv.toml")), absent(folder.resolve("pyproject.toml")),
                absent(folder.resolve("uv.lock")), absent(folder.resolve(".python-version")),
                absent(folder.resolve(".venv")));
    }

    private static List<LockedPath> concat(List<LockedPath> first, List<LockedPath> second) {
        var all = new ArrayList<>(first);
        all.addAll(second);
        return all;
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
        executable(node.resolve("bin/node"), ELF);
        var npxScript = executable(node.resolve("lib/node_modules/npm/bin/npx-cli.js"),
                "#!" + root.resolve("sys/bin/env") + " node\nrequire('../lib/cli.js')\n");
        Files.createSymbolicLink(node.resolve("bin/npx"), npxScript);
        var env = executable(root.resolve("sys/bin/env"), ELF);

        var lock = lock("npx", List.of("-y", "cowsay@1.6.0"), Map.of("PATH", ahead + ":" + node.resolve("bin")));

        assertEquals(concat(List.of(new LockedPath(ahead.resolve("npx"), Shape.MISSING_FILE), present(root.resolve("sys")),
                        new LockedPath(ahead.resolve("node"), Shape.MISSING_FILE), present(node),
                        new LockedPath(home.resolve(".npm"), Shape.MISSING_FOLDER),
                        new LockedPath(home.resolve(".npmrc"), Shape.MISSING_FILE)), npmProjectAbsent(root)),
                lockedHere(lock));
        assertTrue(lock.covers(npxScript) && lock.covers(env), "npm's script and env lie in what is locked");
        assertEquals(List.of(root, ahead, home), pinnedHere(lock));
        assertTrue(lock.ownCaches());
    }

    /**
     * npm takes its project from the nearest folder at or above its working folder that holds a package.json or a
     * node_modules, reads that folder's .npmrc, and npx runs a node_modules/.bin program there before any it downloads;
     * past a package.json, npm still looks above for a workspace root that names it (each measured with npm 12.2.1).
     * So those names are locked in the working folder and every folder above it: one there as it is, a missing .npmrc
     * as a missing file, which on Linux is made empty, and a missing package.json or node_modules as absent, made
     * nowhere, since an empty one would change what npm does.
     */
    @Test
    void anNpxServerLocksNpmsProjectFilesInItsWorkingFolderAndEveryFolderAbove() throws IOException {
        var app = Files.createDirectories(root.resolve("jclaw/app"));
        var project = Files.writeString(root.resolve("jclaw/package.json"), "{}");
        executable(root.resolve("n/bin/npx"), ELF);

        var lock = LoosenedServerPrograms.lockFor(List.of(new Start("npx", List.of("-y", "cowsay"),
                Map.of("PATH", root.resolve("n/bin").toString()), false)), new Host(home, "/nonexistent-jf731", app));

        assertEquals(npmProjectAbsent(app), lockedIn(lock, app));
        assertEquals(List.of(missingFile(root.resolve("jclaw/.npmrc")), present(project),
                absent(root.resolve("jclaw/node_modules"))), lockedIn(lock, root.resolve("jclaw")));
        assertEquals(concat(List.of(present(root.resolve("n"))), npmProjectAbsent(root)), lockedIn(lock, root));
    }

    /**
     * npx runs a package installed in npm's global folder, through the program the global bin folder has for it, before
     * any it downloads (measured with npm 12.2.1), and npm reads settings from the prefix's etc/npmrc: all three are
     * locked for the prefix npm's own npmrc names, as Homebrew's node has it, and for one the environment names.
     */
    @Test
    void anNpxServerLocksNpmsGlobalPackagesSettingsAndTheCommandsGlobalProgram() throws IOException {
        var npm = root.resolve("cellar/node/lib/node_modules/npm");
        var npxScript = executable(npm.resolve("bin/npx-cli.js"), ELF);
        var brew = root.resolve("brew");
        Files.writeString(npm.resolve("npmrc"), "prefix = " + brew + "\n");
        Files.createSymbolicLink(Files.createDirectories(brew.resolve("bin")).resolve("npx"), npxScript);
        var global = Files.createDirectories(brew.resolve("lib/node_modules"));
        var other = root.resolve("other");

        var lock = lock("npx", List.of("--yes", "@scope/cowsay@1.6.0", "--quiet"),
                Map.of("PATH", brew.resolve("bin").toString(), "npm_config_prefix", other.toString()));

        assertEquals(List.of(new LockedPath(brew.resolve("bin/npx"), Shape.LINK), present(npm),
                        new LockedPath(other.resolve("lib/node_modules"), Shape.MISSING_FOLDER),
                        missingFile(other.resolve("etc/npmrc")), absent(other.resolve("bin/cowsay")),
                        present(global), missingFile(brew.resolve("etc/npmrc")), absent(brew.resolve("bin/cowsay"))),
                lockedHere(lock).stream().filter(l -> !l.path().startsWith(home) && !root.equals(l.path().getParent()))
                        .toList());
    }

    /**
     * npm's own options in the server's arguments move its files, and the lock follows them: the defaults stay locked
     * too, since one after the package npx runs is the package's own, which this reading cannot tell apart. Past a
     * {@code --} every word is the command's, and moves nothing.
     */
    @Test
    void npmsFilesAreLockedWhereTheServersArgumentsPutThem() throws IOException {
        executable(root.resolve("n/bin/npm"), ELF);
        var cache = Files.createDirectories(root.resolve("npm-cache"));
        var prefix = Files.createDirectories(root.resolve("project"));
        var userconfig = Files.writeString(root.resolve("npmrc"), "");
        var commands = Files.createDirectories(root.resolve("commands-cache"));

        var lock = lock("npm", List.of("exec", "--cache", cache.toString(), "--prefix=" + prefix,
                "--userconfig", userconfig.toString(), "--", "x", "--cache", commands.toString()),
                Map.of("PATH", root.resolve("n/bin").toString()));

        // The cache and settings the options name and the defaults; the prefix --prefix names, with the command's
        // program in it; and npm's project files there and in the working folder. Not the cache past --.
        assertEquals(concat(concat(List.of(present(root.resolve("n")), present(userconfig), present(cache),
                        new LockedPath(home.resolve(".npm"), Shape.MISSING_FOLDER), missingFile(home.resolve(".npmrc")),
                        new LockedPath(prefix.resolve("lib/node_modules"), Shape.MISSING_FOLDER),
                        missingFile(prefix.resolve("etc/npmrc")), absent(prefix.resolve("bin/x"))), npmProjectAbsent(root)),
                        npmProjectAbsent(prefix)),
                lockedHere(lock));
        assertFalse(lock.covers(commands), "an option past -- is the command's");
    }

    /** {@code uvx} from its own installation: that, and uv's cache, tools and Pythons, and configuration. */
    @Test
    void aUvxServerLocksUvsInstallationCachesDataAndConfiguration() throws IOException {
        var uv = root.resolve("uv");
        executable(uv.resolve("bin/uvx"), ELF);

        var lock = lock("uvx", List.of("workspace-mcp", "--tool-tier", "complete"), Map.of("PATH", uv.resolve("bin").toString()));

        assertEquals(concat(List.of(present(uv), new LockedPath(home.resolve(".cache/uv"), Shape.MISSING_FOLDER),
                        new LockedPath(home.resolve(".local/share/uv"), Shape.MISSING_FOLDER),
                        new LockedPath(home.resolve(".config/uv"), Shape.MISSING_FOLDER)), uvProjectAbsent(root)),
                lockedHere(lock));
        assertEquals(List.of(root, home, home.resolve(".cache"), home.resolve(".config"), home.resolve(".local"),
                home.resolve(".local/share")), pinnedHere(lock), "each folder above a lock, made or not");
        assertTrue(lock.ownCaches());
    }

    /** The server's own settings move uv's and npm's files, and the lock follows them. */
    @Test
    void theRunnersFilesAreLockedWhereTheServersEnvironmentPutsThem() throws IOException {
        var uv = root.resolve("uv");
        executable(uv.resolve("bin/uv"), ELF);
        var cache = Files.createDirectories(root.resolve("uv-cache"));
        var settings = Map.of("PATH", uv.resolve("bin").toString(), "UV_CACHE_DIR", cache.toString(),
                "XDG_DATA_HOME", root.resolve("data").toString(), "XDG_CONFIG_HOME", root.resolve("config").toString(),
                "UV_TOOL_DIR", root.resolve("tools").toString());

        assertEquals(concat(List.of(present(uv), present(cache), new LockedPath(root.resolve("tools"), Shape.MISSING_FOLDER),
                        new LockedPath(root.resolve("data/uv"), Shape.MISSING_FOLDER),
                        new LockedPath(root.resolve("config/uv"), Shape.MISSING_FOLDER)), uvProjectAbsent(root)),
                lockedHere(lock("uv", List.of("tool", "run", "x"), settings)));

        var npm = Files.createDirectories(root.resolve("npm-cache"));
        var npmrc = Files.writeString(root.resolve("npmrc"), "");
        executable(root.resolve("n/bin/npm"), ELF);
        assertEquals(concat(List.of(present(root.resolve("n")), present(npm), present(npmrc)), npmProjectAbsent(root)),
                lockedHere(lock("npm", List.of("exec", "x"), Map.of("PATH", root.resolve("n/bin").toString(),
                        "npm_config_cache", npm.toString(), "npm_config_userconfig", npmrc.toString()))));
    }

    /**
     * uv's --directory runs it in that folder, against which a relative argument is found and in which uv finds its
     * project. So the MCP quickstart's form, uv --directory <folder> run weather.py, locks the script, and uv's project
     * files in that folder and every folder above it, its environment and lock file included. JClaw's working folder
     * counts as well, since an option after the command uv runs is that command's, which this reading cannot tell apart.
     * A missing uv.toml is absent, made nowhere: uv reads one in a folder instead of the pyproject.toml beside it.
     */
    @Test
    void uvsQuickstartFormLocksTheScriptAndTheProjectInTheFolderItsDirectoryOptionNames() throws IOException {
        var weather = Files.createDirectories(root.resolve("weather"));
        var script = Files.writeString(weather.resolve("weather.py"), "print('weather')\n");
        var venv = Files.createDirectories(weather.resolve(".venv"));
        var pyproject = Files.writeString(weather.resolve("pyproject.toml"), "[project]\nname = 'weather'\n");
        var uvLock = Files.writeString(weather.resolve("uv.lock"), "");
        executable(root.resolve("uv/bin/uv"), ELF);
        var app = Files.createDirectories(root.resolve("app"));

        var lock = LoosenedServerPrograms.lockFor(List.of(new Start("uv", List.of("--directory", weather.toString(), "run",
                "weather.py"), Map.of("PATH", root.resolve("uv/bin").toString()), false)), new Host(home, "/nonexistent-jf731", app));

        assertEquals(List.of(present(script), absent(weather.resolve("uv.toml")), present(pyproject), present(uvLock),
                absent(weather.resolve(".python-version")), present(venv)), lockedIn(lock, weather));
        assertEquals(uvProjectAbsent(app), lockedIn(lock, app));
    }

    /** uv's own options in the server's arguments move its files and pick its Python, and the lock follows them. */
    @Test
    void uvsFilesAreLockedWhereTheServersArgumentsPutThem() throws IOException {
        executable(root.resolve("uv/bin/uvx"), ELF);
        var python = executable(root.resolve("py/bin/python3"), ELF);
        var named = executable(root.resolve("named/bin/python3"), ELF);
        var cache = Files.createDirectories(root.resolve("uv-cache"));
        var config = Files.writeString(root.resolve("uv-settings.toml"), "");
        var project = Files.createDirectories(root.resolve("project"));

        var lock = lock("uvx", List.of("--cache-dir=" + cache, "--config-file", config.toString(), "--project",
                project.toString(), "--python", python.toString(), "tool"), Map.of("PATH", root.resolve("uv/bin").toString(),
                "UV_PYTHON", named.toString()));

        // The cache and settings the options name, the default cache besides, which a command's own option cannot
        // move; the Pythons --python and UV_PYTHON name, installation and all; and uv's project files in the working
        // folder and the one --project names. PATH holds neither python3 nor python, so each is refused in its folder.
        assertEquals(concat(concat(List.of(present(root.resolve("uv")), present(config), present(cache),
                        new LockedPath(home.resolve(".cache/uv"), Shape.MISSING_FOLDER),
                        new LockedPath(home.resolve(".local/share/uv"), Shape.MISSING_FOLDER),
                        new LockedPath(home.resolve(".config/uv"), Shape.MISSING_FOLDER),
                        present(root.resolve("py")), present(root.resolve("named"))), uvProjectAbsent(root)),
                        uvProjectAbsent(project)),
                lockedHere(lock));
    }

    /**
     * The Python uv runs a tool with, where it has none of its own: python3 or python as the server's PATH finds them,
     * with the installation around it, and those names in every folder ahead, as for the command.
     */
    @Test
    void aUvxServerLocksThePythonItsPathFinds() throws IOException {
        var ahead = Files.createDirectories(root.resolve("ahead"));
        executable(root.resolve("uv/bin/uvx"), ELF);
        executable(root.resolve("py/bin/python3"), ELF);

        var lock = lock("uvx", List.of("tool"), Map.of("PATH", ahead + ":" + root.resolve("uv/bin") + ":"
                + root.resolve("py/bin")));

        assertEquals(concat(List.of(missingFile(ahead.resolve("uvx")), present(root.resolve("uv")),
                        new LockedPath(home.resolve(".cache/uv"), Shape.MISSING_FOLDER),
                        new LockedPath(home.resolve(".local/share/uv"), Shape.MISSING_FOLDER),
                        new LockedPath(home.resolve(".config/uv"), Shape.MISSING_FOLDER),
                        missingFile(ahead.resolve("python3")), present(root.resolve("py")),
                        missingFile(ahead.resolve("python"))), uvProjectAbsent(root)),
                lockedHere(lock));
    }

    /**
     * A script the command names directly, the interpreter its {@code #!} line names, and each argument naming a file,
     * a {@code --name=value} one included: never a folder, which holds what the server works on, nor a word that names
     * nothing.
     */
    @Test
    void aScriptItsInterpreterAndEachFileArgumentAreLocked() throws IOException {
        var interpreter = executable(root.resolve("python/bin/python3"), ELF);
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
        executable(root.resolve("node/bin/node"), ELF);

        var lock = lock("node", List.of(link.toString()), Map.of("PATH", root.resolve("node/bin").toString()));

        assertEquals(List.of(present(root.resolve("node")), new LockedPath(link, Shape.LINK), present(target)),
                lock.locked());
    }

    /**
     * A link among the folders above an argument, such as a {@code current} folder pointing at a release, is locked
     * with its folder pinned: a command that pointed it elsewhere would have the argument name a file of its own.
     */
    @Test
    void aLinkAmongAnArgumentsFoldersIsLockedWithItsFolderPinned() throws IOException {
        var script = Files.writeString(Files.createDirectories(root.resolve("srv/v2")).resolve("server.js"), "");
        var current = Files.createSymbolicLink(root.resolve("srv/current"), Path.of("v2"));
        executable(root.resolve("node/bin/node"), ELF);

        var lock = lock("node", List.of(current.resolve("server.js").toString()),
                Map.of("PATH", root.resolve("node/bin").toString()));

        assertEquals(List.of(present(root.resolve("node")), new LockedPath(current, Shape.LINK), present(script)),
                lock.locked());
        assertEquals(List.of(root, root.resolve("srv"), root.resolve("srv/v2")), pinnedHere(lock));
    }

    /**
     * A {@code PATH} folder reached through a link, as Homebrew's {@code opt/<formula>/bin} is, locks the link: a command
     * that pointed it at a folder of its own would have the server start its program.
     */
    @Test
    void aPathFolderReachedThroughALinkLocksTheLink() throws IOException {
        var keg = root.resolve("brew/Cellar/node/26");
        executable(keg.resolve("bin/node"), ELF);
        var opt = Files.createSymbolicLink(Files.createDirectories(root.resolve("brew/opt")).resolve("node"),
                Path.of("../Cellar/node/26"));

        assertEquals(List.of(new LockedPath(opt, Shape.LINK), present(keg)),
                lock("node", List.of(), Map.of("PATH", opt.resolve("bin").toString())).locked());
    }

    /**
     * A program whose {@code bin} folder sits beside JClaw's own folder: the fence leaves the folder above unlocked,
     * since locking it would lock JClaw's, and the program keeps its own file's lock rather than going with it.
     */
    @Test
    void aProgramBesideJclawsFolderKeepsItsOwnLockWhereTheFenceLeavesTheFolderAboveUnlocked() throws IOException {
        var src = home.resolve("src");
        var program = executable(src.resolve("bin/mcp-server"), ELF);
        var jclaw = Files.createDirectories(src.resolve("jclaw"));
        var fence = new HarnessSandbox.MainFence(List.of(jclaw), jclaw.resolve("workspace"), List.of(jclaw.resolve("data")),
                List.of(), 4242L);
        var start = List.of(new Start(program.toString(), List.of(), Map.of(), false));

        assertEquals(List.of(present(src)), LoosenedServerPrograms.lockFor(start, host()).locked(),
                "unfenced, the installation above bin");
        var fenced = fence.withPrograms(LoosenedServerPrograms.lockFor(start, host(), fence::mayLock)).programs();
        assertEquals(List.of(present(program)), fenced.locked());
        assertEquals(List.of(root, home, src, src.resolve("bin")), pinnedHere(fenced));
    }

    /** Interpreters are followed four {@code #!} lines deep: the fourth is locked, the fifth is not. */
    @Test
    void interpretersAreFollowedFourDeep() throws IOException {
        var scripts = new ArrayList<Path>();
        for (int i = 0; i <= 5; i++) scripts.add(root.resolve("c" + i + "/s" + i));
        executable(scripts.get(5), ELF);
        for (int i = 4; i >= 0; i--) executable(scripts.get(i), "#!" + scripts.get(i + 1) + "\n");

        assertEquals(scripts.subList(0, 5).stream().map(LoosenedServerProgramsTest::present).toList(),
                lock(scripts.getFirst().toString(), List.of(), Map.of()).locked());
    }

    /**
     * A {@code #!} line as long as the kernel reads, its newline included, names its interpreter; one a byte longer the
     * kernel does not start, on macOS, or starts only where the interpreter's name ends inside it, on Linux, which this
     * one's does not: its interpreter is not locked, nor a path cut from it.
     */
    @Test
    void aShebangLineIsReadUpToTheKernelsLimit() throws IOException {
        var limit = LoosenedServerPrograms.SHEBANG_BYTES;
        var fits = executable(pathOfLength(root.resolve("fits"), limit - 3), ELF);
        var over = executable(pathOfLength(root.resolve("over"), limit - 2), ELF);
        var atLimit = executable(root.resolve("a/server"), "#!" + fits + "\n");
        var pastLimit = executable(root.resolve("b/server"), "#!" + over + "\n");
        assertEquals(limit, Files.readAllLines(atLimit).getFirst().length() + 1);

        assertEquals(List.of(present(atLimit), present(fits)), lock(atLimit.toString(), List.of(), Map.of()).locked());
        assertEquals(List.of(present(pastLimit)), lock(pastLimit.toString(), List.of(), Map.of()).locked());
    }

    /**
     * Linux hands the interpreter what follows its name as one argument, so {@code env} looks that up whole; a line with
     * no newline in its 256 bytes keeps 255 and starts where the interpreter's name ends inside them, with that argument
     * cut short (measured on Linux 7.0.14: env ran a program named by the cut argument). macOS splits the rest at spaces
     * and tabs, and starts no cut line. Neither strips a carriage return.
     */
    @Test
    void aShebangLineNamesWhatEachKernelStarts() {
        var env = "#!/usr/bin/env ";
        var cutArgument = env + "p".repeat(600);
        assertEquals(List.of("/usr/bin/env", "p".repeat(255 - env.length())), interpreter(cutArgument, false));
        assertEquals(List.of(), interpreter(cutArgument, true));

        var cutInterpreter = "#!" + "/x".repeat(300);
        assertEquals(List.of(), interpreter(cutInterpreter, false));
        assertEquals(List.of(), interpreter(cutInterpreter, true));

        var cutAfterOptions = "#!/bin/sh -x" + " ".repeat(600);
        assertEquals(List.of("/bin/sh"), interpreter(cutAfterOptions, false));
        assertEquals(List.of(), interpreter(cutAfterOptions, true));

        assertEquals(List.of("/usr/bin/env", "python3 -u"), interpreter(env + "python3 -u\n", false));
        assertEquals(List.of("/usr/bin/env", "python3"), interpreter(env + "python3 -u\n", true));
        assertEquals(List.of("/usr/bin/env", "python3"), interpreter(env + "-S python3 -u\n", false));
        assertEquals(List.of("/usr/bin/env", "python3"), interpreter(env + "-S python3 -u\n", true));
        assertEquals(List.of("/usr/bin/env", "node\r"), interpreter(env + "node\r\n", false));
        assertEquals(List.of("/usr/bin/env", "node\r"), interpreter(env + "node\r\n", true));

        var newlineAtTheLimit = env + "q".repeat(255 - env.length()) + "\n";
        assertEquals(List.of("/usr/bin/env", "q".repeat(255 - env.length())), interpreter(newlineAtTheLimit, false));
        assertEquals(List.of(), interpreter("echo no shebang\n", false));
    }

    /**
     * env runs its program from the {@code PATH} the line sets, from {@code -P}'s on macOS, from execvp's default once the
     * line clears or unsets {@code PATH}, and from the folder {@code -C} names, as the kernel splits the line (measured
     * on macOS 27.2.1 and Linux 7.0.14). On Linux an assignment alone is one argument, which names no program.
     */
    @Test
    void anEnvLineNamesWhereEnvLooksForItsProgram() {
        var env = "#!/usr/bin/env ";
        for (var mac : List.of(true, false)) {
            var on = "mac=" + mac;
            assertEquals(new Shebang("/usr/bin/env", "node", "/t", null), shebang(env + "-S PATH=/t node\n", mac), on);
            assertEquals(new Shebang("/usr/bin/env", "node", "/t:${PATH}", null),
                    shebang(env + "-S PATH=/t:${PATH} node\n", mac), on);
            assertEquals(new Shebang("/usr/bin/env", "node", "/usr/bin:/bin", null), shebang(env + "-S -i node\n", mac), on);
            assertEquals(new Shebang("/usr/bin/env", "node", "/t", null), shebang(env + "-S -i PATH=/t node\n", mac), on);
            assertEquals(new Shebang("/usr/bin/env", "node", "/usr/bin:/bin", null),
                    shebang(env + "-S -u PATH node\n", mac), on);
            assertEquals(new Shebang("/usr/bin/env", "node", "/usr/bin:/bin", null),
                    shebang(env + "-S --unset=PATH node\n", mac), on);
            assertEquals(new Shebang("/usr/bin/env", "node", null, null), shebang(env + "-S -u HOME node\n", mac), on);
            assertEquals(new Shebang("/usr/bin/env", "sub/tool", null, "/c"), shebang(env + "-S -C /c sub/tool\n", mac), on);
            assertEquals(new Shebang("/usr/bin/env", "sub/tool", null, "/c"),
                    shebang(env + "-S --chdir=/c sub/tool\n", mac), on);
        }
        assertEquals(new Shebang("/usr/bin/env", "node", "/t", null), shebang(env + "PATH=/t node\n", true));
        assertEquals(new Shebang("/usr/bin/env", "node", "/t", null), shebang(env + "-P /t node\n", true));
        assertEquals(new Shebang("/usr/bin/env", null, null, null), shebang(env + "PATH=/t node\n", false));
    }

    /**
     * A program an env line has env find on a {@code PATH} of its own, or in a folder of its own, is locked there, and
     * nothing is looked up for it on the server's {@code PATH}, where env does not look.
     */
    @Test
    void theProgramAnEnvLineRunsIsLockedWhereEnvFindsIt() throws IOException {
        var env = executable(root.resolve("sys/bin/env"), ELF);
        var node = executable(root.resolve("tools/node"), ELF);
        var tool = executable(root.resolve("c/sub/tool"), ELF);
        var onItsPath = executable(root.resolve("srv/server"), "#!" + env + " -S PATH=" + node.getParent() + " node\n");
        var inItsFolder = executable(root.resolve("srv/other"), "#!" + env + " -S -C " + root.resolve("c") + " sub/tool\n");
        var serverPath = Map.of("PATH", Files.createDirectories(root.resolve("elsewhere")).toString());

        assertEquals(List.of(present(onItsPath), present(root.resolve("sys")), present(node)),
                lockedHere(lock(onItsPath.toString(), List.of(), serverPath)));
        assertEquals(List.of(present(inItsFolder), present(root.resolve("sys")), present(tool)),
                lockedHere(lock(inItsFolder.toString(), List.of(), serverPath)));
    }

    /** The interpreter a {@code #!} line names, then for env the program it runs: empty where there is no such line. */
    private static List<String> interpreter(String head, boolean mac) {
        var shebang = shebang(head, mac);
        if (shebang == null) return List.of();
        return shebang.program() == null ? List.of(shebang.interpreter())
                : List.of(shebang.interpreter(), shebang.program());
    }

    private static @Nullable Shebang shebang(String head, boolean mac) {
        return LoosenedServerPrograms.shebang(head.getBytes(StandardCharsets.UTF_8), mac);
    }

    /**
     * Each link on the way from a server's program to its file is locked where a command could point it elsewhere: one
     * a link in a folder no command writes leads to, and one a link at the program's own name leads to. A link in such
     * a folder is followed though nothing could change it there.
     */
    @Test
    void everyLinkALinkLeadsThroughIsLockedWhereACommandCouldRepointIt() throws IOException {
        var real = executable(root.resolve("real/server"), ELF);
        var named = Files.createSymbolicLink(Files.createDirectories(root.resolve("links")).resolve("server"),
                Path.of("../real/server"));
        var readOnly = Files.createDirectories(root.resolve("ro"));
        var entry = Files.createSymbolicLink(readOnly.resolve("server"), Path.of("../links/server"));
        var release = executable(root.resolve("releases/v1/server"), ELF);
        var current = Files.createSymbolicLink(Files.createDirectories(root.resolve("rw")).resolve("app"),
                Path.of("../releases/v1"));
        var app = Files.createSymbolicLink(readOnly.resolve("app"), Path.of("../rw/app"));
        Files.setPosixFilePermissions(readOnly, PosixFilePermissions.fromString("r-xr-xr-x"));
        try {
            assumeFalse(Files.isWritable(readOnly), "a process that writes any folder, as root does, changes every link");

            assertEquals(List.of(new LockedPath(named, Shape.LINK), new LockedPath(entry, Shape.LINK), present(real)),
                    lock(entry.toString(), List.of(), Map.of()).locked());
            assertEquals(List.of(new LockedPath(current, Shape.LINK), present(release)),
                    lock(app.resolve("server").toString(), List.of(), Map.of()).locked());
        } finally {
            Files.setPosixFilePermissions(readOnly, PosixFilePermissions.fromString("rwxr-xr-x"));
        }
    }

    /** A path of {@code length} characters under {@code base}, in folders short enough for any file system. */
    private static Path pathOfLength(Path base, int length) {
        var path = base;
        while (length - path.toString().length() > 101) path = path.resolve("d".repeat(99));
        return path.resolve("p".repeat(length - path.toString().length() - 1));
    }

    /**
     * A program directly in a {@code bin} folder many programs share locks only its own file: in {@code ~/.local}, which
     * {@code uv tool install} and {@code pipx} fill, and in the home folder itself.
     */
    @Test
    void aProgramInASharedFolderLocksOnlyItsOwnFile() throws IOException {
        var local = executable(home.resolve(".local/bin/workspace-mcp"), ELF);
        var own = executable(home.resolve("bin/tool"), ELF);

        assertEquals(List.of(present(local)), lock(local.toString(), List.of(), Map.of()).locked());
        assertEquals(List.of(present(own)), lock(own.toString(), List.of(), Map.of()).locked());
    }

    /**
     * Go's, Cargo's, Bun's and Deno's folders in the home folder keep many programs and the caches the Main Agent's
     * builds use; their programs are single files, so one there locks only itself.
     */
    @Test
    void aProgramInAToolchainsHomeFolderLocksOnlyItsOwnFile() throws IOException {
        for (var toolchain : List.of("go", ".cargo", ".bun", ".deno")) {
            var program = executable(home.resolve(toolchain + "/bin/server"), ELF);
            Files.createDirectories(home.resolve(toolchain + "/pkg"));

            assertEquals(List.of(present(program)), lock(program.toString(), List.of(), Map.of()).locked(), toolchain);
        }
    }

    /**
     * A conda installation's programs and the Python and libraries they run are locked, its bin and lib folders,
     * but not its other environments or its package cache, which the Main Agent's own conda work writes.
     */
    @Test
    void aCondaInstallationLocksItsProgramsAndLibrariesOnly() throws IOException {
        var conda = home.resolve("miniconda3");
        Files.createDirectories(conda.resolve("conda-meta"));
        Files.createDirectories(conda.resolve("lib/python3.13"));
        Files.createDirectories(conda.resolve("envs/other/bin"));
        var python = executable(conda.resolve("bin/python3"), ELF);
        var server = executable(conda.resolve("bin/mcp-server"), "#!" + python + "\n");

        assertEquals(List.of(present(conda.resolve("bin")), present(conda.resolve("lib"))),
                lock(server.toString(), List.of(), Map.of()).locked());
    }

    /** A name already in a folder ahead, but not executable, is locked as it is, so it cannot be made so. */
    @Test
    void aNameAheadThatIsNoProgramIsLockedAsItIs() throws IOException {
        var ahead = Files.createDirectories(root.resolve("ahead"));
        var plain = Files.writeString(ahead.resolve("tool"), "not a program");
        var tool = executable(root.resolve("bin/tool"), ELF);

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
        executable(root.resolve("server-path/bin/tool"), ELF);
        executable(root.resolve("jclaw-path/bin/tool"), ELF);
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
        executable(root.resolve("n/bin/npx"), ELF);

        for (var cache : List.of(home, root)) {
            assertEquals(concat(List.of(present(root.resolve("n")), new LockedPath(home.resolve(".npmrc"), Shape.MISSING_FILE)),
                    npmProjectAbsent(root)), lockedHere(lock("npx", List.of(), Map.of("PATH", root.resolve("n/bin").toString(),
                            "npm_config_cache", cache.toString()))), cache.toString());
        }
    }

    /**
     * On a volume that ignores letter case, as macOS's does, a case variant of a locked path is that path whether it
     * exists or not: Seatbelt matches it so, and the in-process check must too.
     */
    @Test
    void aLetterCaseVariantIsCoveredOnlyWhereCaseIsIgnored() {
        var lock = new ProgramLock(List.of(missingFile(Path.of("/Users/op/.npmrc")),
                new LockedPath(Path.of("/Users/op/.config/uv"), Shape.MISSING_FOLDER)), List.of(), true);

        assertTrue(lock.covers(Path.of("/Users/op/.NPMRC"), true));
        assertTrue(lock.covers(Path.of("/Users/op/.Config/UV/uv.toml"), true));
        assertFalse(lock.covers(Path.of("/Users/op/.NPMRC"), false));
        assertFalse(lock.covers(Path.of("/Users/op/.npmrc.bak"), true));
        assertFalse(lock.covers(Path.of("/Users/op/.config"), true), "a folder above a locked path is not in it");
        assertTrue(lock.reaches(Path.of("/Users/op/.CONFIG"), true), "but replacing it whole would change one");
        assertFalse(lock.reaches(Path.of("/Users/op/.CONFIG"), false));
        assertFalse(lock.reaches(Path.of("/Users/op/.cache"), true));
    }

    /**
     * A loosened server behind the fence whose npx would write the cache another loosened server, run unfenced, starts
     * from gets runner files of its own, so that cache stays locked for it; the unfenced one keeps the operator's.
     */
    @Test
    void aFencedServerWhoseRunnerSharesAnothersCacheGetsRunnerFilesOfItsOwn() throws IOException {
        executable(root.resolve("n/bin/npx"), ELF);
        var env = Map.of("PATH", root.resolve("n/bin").toString());
        var fenced = new Start("npx", List.of("-y", "a-mcp"), env, false);
        var unfenced = new Start("npx", List.of("-y", "b-mcp"), env, true);
        var own = root.resolve("own");

        var running = LoosenedServerPrograms.asTheyRun(List.of(new Loosened(7, fenced, Set.of("PATH")),
                new Loosened(8, unfenced, Set.of("PATH"))), host(), own);

        var withOwn = new HashMap<>(env);
        withOwn.putAll(Map.of("npm_config_cache", own.resolve("7/npm").toString(), "UV_CACHE_DIR",
                own.resolve("7/uv").toString(), "UV_TOOL_DIR", own.resolve("7/uv-tools").toString(),
                "UV_PYTHON_INSTALL_DIR", own.resolve("7/uv-python").toString()));
        assertEquals(List.of(new Start("npx", List.of("-y", "a-mcp"), withOwn, false), unfenced), running);
        var forTheFencedOne = LoosenedServerPrograms.lockFor(List.of(running.get(1)), host());
        assertTrue(forTheFencedOne.covers(home.resolve(".npm/_npx/0123/node_modules/b-mcp/index.js")));
        assertFalse(forTheFencedOne.covers(own.resolve("7/npm/_npx")));
        assertTrue(LoosenedServerPrograms.lockFor(List.of(running.getFirst()), host()).covers(own.resolve("7/npm/_npx")),
                "its own cache is locked for every other process behind the fence");
    }

    /** Where no other loosened server's start uses what its runner writes, a server keeps the operator's caches. */
    @Test
    void aFencedServerWhoseRunnerSharesNothingKeepsTheOperatorsCaches() throws IOException {
        executable(root.resolve("n/bin/npx"), ELF);
        var npx = new Start("npx", List.of("-y", "a-mcp"), Map.of("PATH", root.resolve("n/bin").toString()), false);
        var script = new Start(executable(root.resolve("srv/server.sh"), "#!/bin/sh\n").toString(), List.of(), Map.of(), true);

        assertEquals(List.of(npx), LoosenedServerPrograms.asTheyRun(List.of(new Loosened(7, npx, Set.of())), host(),
                root.resolve("own")), "alone");
        assertEquals(List.of(npx, script), LoosenedServerPrograms.asTheyRun(List.of(new Loosened(7, npx, Set.of()),
                new Loosened(8, script, Set.of())), host(), root.resolve("own")), "beside a script");
    }

    /** A runner variable the server's own settings set stands: the operator chose that cache, which stays locked for it. */
    @Test
    void aRunnerVariableTheServersSettingsSetStands() throws IOException {
        executable(root.resolve("n/bin/npx"), ELF);
        var env = Map.of("PATH", root.resolve("n/bin").toString(), "npm_config_cache", home.resolve(".npm").toString());
        var fenced = new Start("npx", List.of("-y", "a-mcp"), env, false);
        var unfenced = new Start("npx", List.of("-y", "b-mcp"), Map.of("PATH", root.resolve("n/bin").toString()), true);
        var own = root.resolve("own");

        var running = LoosenedServerPrograms.asTheyRun(List.of(new Loosened(7, fenced, env.keySet()),
                new Loosened(8, unfenced, Set.of("PATH"))), host(), own);

        var expected = new HashMap<>(env);
        expected.putAll(Map.of("UV_CACHE_DIR", own.resolve("7/uv").toString(), "UV_TOOL_DIR",
                own.resolve("7/uv-tools").toString(), "UV_PYTHON_INSTALL_DIR", own.resolve("7/uv-python").toString()));
        assertEquals(new Start("npx", List.of("-y", "a-mcp"), expected, false), running.getFirst());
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
                        Path.of("/tmp/.java_pid4242"), false, List.of(), List.of(Path.of("/home/op/.Xauthority")),
                        List.of()));
    }

    /**
     * A pinned folder is bound ahead of the first folder above a cookie file that is deeper than it, the cookie folders
     * keeping their order, on each side of the workspaces' bind: a folder bound from the host after one inside it would
     * hide the inner one's bind.
     */
    @Test
    void pinnedFoldersAndCookieFoldersAreBoundOutermostFirstTogether() {
        var argv = HarnessSandbox.mainFenceLinuxArgv(List.of("true"), FENCE.withPrograms(SAMPLE), null, false,
                List.of(), List.of(), List.of(Path.of("/home/op/.local/share"), Path.of("/srv/jclaw/workspace/main/.x")));
        assertEquals(List.of("bwrap", "--unshare-user", "--dev-bind", "/", "/",
                        "--dir", "/home/op/.local", "--bind", "/home/op/.local", "/home/op/.local",
                        "--dev-bind-try", "/home/op/.local/share", "/home/op/.local/share",
                        "--dir", "/home/op/.local/bin", "--bind", "/home/op/.local/bin", "/home/op/.local/bin",
                        "--dev-bind-try", "/srv/jclaw/workspace/main/.x", "/srv/jclaw/workspace/main/.x",
                        "--ro-bind-try", "/srv/jclaw", "/srv/jclaw",
                        "--ro-bind-try", "/opt/play1", "/opt/play1",
                        "--ro-bind-try", "/home/op/.gradle", "/home/op/.gradle",
                        "--bind", "/srv/jclaw/workspace", "/srv/jclaw/workspace",
                        "--dir", "/srv/jclaw/workspace/main", "--bind", "/srv/jclaw/workspace/main",
                        "/srv/jclaw/workspace/main",
                        "--dev-bind-try", "/srv/jclaw/workspace/main/.x", "/srv/jclaw/workspace/main/.x"),
                argv.subList(0, argv.indexOf("--tmpfs")));
    }

    /**
     * A loosened server's own runner files sit in a folder every sandbox hides, which its fence opens to it alone, for
     * reading and writing, right after the hidden folders' rules, with the metadata of each hidden folder above it, which
     * BSD {@code mkdir -p} reads: on Linux bound back writable over their tmpfs. A folder outside every hidden one,
     * already the workspaces' to write, takes no rule.
     */
    @Test
    void aServersOwnFolderInsideAHiddenOneIsOpenedToItAlone() {
        var runnerFiles = Path.of("/srv/jclaw/workspace/.mcp-runner-files");
        var own = runnerFiles.resolve("7").toString();
        var fence = new HarnessSandbox.MainFence(List.of(Path.of("/srv/jclaw")), Path.of("/srv/jclaw/workspace"),
                List.of(Path.of("/srv/jclaw/data"), runnerFiles), List.of(), 4242L);
        var opened = fence.withOwnFolders(List.of(Path.of(own), Path.of("/srv/jclaw/workspace/main/x")));
        var tmux = Path.of("/private/var/t/jclaw-fence-4242-0123abcd");

        var hiddenRule = "(deny file-read* file-write* (subpath \"" + runnerFiles + "\"))\n";
        assertEquals(HarnessSandbox.mainFenceMacosProfile(fence, tmux).replace(hiddenRule, hiddenRule
                        + "(allow file-read-metadata (literal \"" + runnerFiles + "\"))\n"
                        + "(allow file-read* file-write* (subpath \"" + own + "\"))\n"),
                HarnessSandbox.mainFenceMacosProfile(opened, tmux));
        var argv = new ArrayList<>(HarnessSandbox.mainFenceLinuxArgv(List.of("true"), fence, null, false, List.of(),
                List.of(), List.of()));
        argv.addAll(argv.indexOf(runnerFiles.toString()) + 1, List.of("--bind", own, own));
        assertEquals(argv, HarnessSandbox.mainFenceLinuxArgv(List.of("true"), opened, null, false, List.of(), List.of(),
                List.of()));
    }

    /** With nothing locked the fence is the one it was before JF-731, on both hosts. */
    @Test
    void anEmptyLockChangesNeitherTheProfileNorTheArgv() {
        var tmux = Path.of("/private/var/t/jclaw-fence-4242-0123abcd");
        assertEquals(HarnessSandbox.mainFenceMacosProfile(FENCE, tmux),
                HarnessSandbox.mainFenceMacosProfile(FENCE.withPrograms(ProgramLock.NONE), tmux));
        assertEquals(HarnessSandbox.mainFenceLinuxArgv(List.of("true"), FENCE, null, false, List.of(), List.of(),
                        List.of()),
                HarnessSandbox.mainFenceLinuxArgv(List.of("true"), FENCE.withPrograms(ProgramLock.NONE), null, false,
                        List.of(), List.of(), List.of()));
    }
}
