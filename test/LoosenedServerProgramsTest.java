import mcp.LoosenedServerPrograms;
import mcp.LoosenedServerPrograms.Host;
import mcp.LoosenedServerPrograms.Loosened;
import mcp.LoosenedServerPrograms.Shebang;
import mcp.LoosenedServerPrograms.Start;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.function.Executable;
import play.test.UnitTest;
import tools.HarnessSandbox;
import tools.HarnessSandbox.LockedPath;
import tools.HarnessSandbox.LockedPath.Shape;
import tools.HarnessSandbox.ProgramLock;
import tools.HarnessSandbox.SealedFolder;
import utils.SandboxHiddenRoots;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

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

    /**
     * {@link #host()} with the lock held against a user who owns no folder here, so one whose mode denies writing is one
     * that user could not write, as a system folder is to JClaw's.
     */
    private Host othersHost() {
        return new Host(home, "/nonexistent-jf731", root, HarnessSandbox.uid() + 1);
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
        return lock(command, args, env, host());
    }

    private static ProgramLock lock(String command, List<String> args, Map<String, String> env, Host host) {
        return LoosenedServerPrograms.lockFor(List.of(new Start(command, args, env, false)), host);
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

    /** uvx's project files in {@code folder} where none is there: uv's less {@code .python-version}, which uvx never reads. */
    private static List<LockedPath> uvxProjectAbsent(Path folder) {
        return uvProjectAbsent(folder).stream().filter(l -> !l.path().endsWith(".python-version")).toList();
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
     * The global program npx runs need not have its package's name: the {@code package.json} in the package's folder names
     * its programs in {@code bin}, one by one or, for a path alone, by the name it gives the package, which is not the
     * folder's where the package was installed under an alias. From one that cannot be read comes only the package's name.
     */
    @Test
    void anNpxServerLocksTheProgramsItsGlobalPackagesOwnManifestNames() throws IOException {
        executable(root.resolve("n/bin/npx"), ELF);
        var prefix = root.resolve("prefix");
        var installed = Files.createDirectories(prefix.resolve("lib/node_modules/@scope/server"));
        var bin = Files.createDirectories(prefix.resolve("bin"));
        var program = Files.createSymbolicLink(bin.resolve("mcp-server-x"), executable(installed.resolve("index.js"), ELF));
        var settings = Map.of("PATH", root.resolve("n/bin").toString(), "npm_config_prefix", prefix.toString());
        var byTheManifest = List.of(absent(bin.resolve("server")), new LockedPath(program, Shape.LINK));
        var expected = Map.of("{\"name\":\"@scope/server\",\"bin\":{\"mcp-server-x\":\"index.js\"}}", byTheManifest,
                "{\"name\":\"@other/mcp-server-x\",\"bin\":\"index.js\"}", byTheManifest,
                "{\"name\":\"@other/mcp-server-x\",\"bin\":", List.of(absent(bin.resolve("server"))));

        var locked = new HashMap<String, List<LockedPath>>();
        for (var manifest : expected.keySet()) {
            Files.writeString(installed.resolve("package.json"), manifest);
            locked.put(manifest, lockedIn(lock("npx", List.of("-y", "@scope/server"), settings), bin));
        }

        assertEquals(expected, locked);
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
        // Neither is there: a file an argument names is locked whatever its option.
        var userconfig = root.resolve("npmrc");
        var globalconfig = root.resolve("global-npmrc");
        var commands = Files.createDirectories(root.resolve("commands-cache"));

        var lock = lock("npm", List.of("exec", "--cache", cache.toString(), "--prefix=" + prefix,
                "--userconfig", userconfig.toString(), "--globalconfig", globalconfig.toString(), "--", "x",
                "--cache", commands.toString()),
                Map.of("PATH", root.resolve("n/bin").toString()));

        // The cache and settings the options name and the defaults; the prefix --prefix names, with the command's
        // program in it; and npm's project files there and in the working folder. Not the cache past --.
        assertEquals(concat(concat(List.of(present(root.resolve("n")), present(cache),
                        new LockedPath(home.resolve(".npm"), Shape.MISSING_FOLDER), missingFile(userconfig),
                        missingFile(home.resolve(".npmrc")), missingFile(globalconfig), new LockedPath(prefix.resolve("lib/node_modules"), Shape.MISSING_FOLDER),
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
                        new LockedPath(home.resolve(".config/uv"), Shape.MISSING_FOLDER)), uvxProjectAbsent(root)),
                lockedHere(lock));
        assertEquals(List.of(root, home, home.resolve(".cache"), home.resolve(".config"), home.resolve(".local"),
                home.resolve(".local/share")), pinnedHere(lock), "each folder above a lock, made or not");
        assertTrue(lock.ownCaches());
    }

    /**
     * The server's own settings move uv's and npm's files, and the lock follows them, npm's named in lower case or upper.
     * npm's global packages are those of the prefix a setting names and of the one its npmrc does, whose {@code ~/} is the
     * home folder.
     */
    @Test
    void theRunnersFilesAreLockedWhereTheServersEnvironmentPutsThem() throws IOException {
        var uv = root.resolve("uv");
        executable(uv.resolve("bin/uv"), ELF);
        var cache = Files.createDirectories(root.resolve("uv-cache"));
        var config = Files.writeString(root.resolve("uv-settings.toml"), "");
        var settings = Map.of("PATH", uv.resolve("bin").toString(), "UV_CACHE_DIR", cache.toString(),
                "XDG_DATA_HOME", root.resolve("data").toString(), "XDG_CONFIG_HOME", root.resolve("config").toString(),
                "UV_TOOL_DIR", root.resolve("tools").toString(), "UV_CONFIG_FILE", config.toString());

        assertEquals(concat(List.of(present(uv), present(cache), new LockedPath(root.resolve("tools"), Shape.MISSING_FOLDER),
                        new LockedPath(root.resolve("data/uv"), Shape.MISSING_FOLDER),
                        new LockedPath(root.resolve("config/uv"), Shape.MISSING_FOLDER), present(config)),
                        uvProjectAbsent(root)),
                lockedHere(lock("uv", List.of("tool", "run", "x"), settings)));

        var npm = Files.createDirectories(root.resolve("npm-cache"));
        var npmrc = Files.writeString(root.resolve("npmrc"), "prefix=~/.npm-global\n");
        var globalNpmrc = Files.writeString(root.resolve("global-npmrc"), "");
        var prefix = root.resolve("prefix");
        executable(root.resolve("n/bin/npm"), ELF);
        var npmSettings = Map.of("npm_config_cache", npm, "npm_config_userconfig", npmrc, "npm_config_globalconfig",
                globalNpmrc, "npm_config_prefix", prefix);
        var expected = concat(concat(List.of(present(root.resolve("n")), present(npm), present(npmrc), present(globalNpmrc)),
                        Stream.of(prefix, home.resolve(".npm-global")).flatMap(p -> Stream.of(
                                new LockedPath(p.resolve("lib/node_modules"), Shape.MISSING_FOLDER),
                                missingFile(p.resolve("etc/npmrc")), absent(p.resolve("bin/x")))).toList()),
                npmProjectAbsent(root));
        for (var spelled : List.<UnaryOperator<String>>of(UnaryOperator.identity(), String::toUpperCase)) {
            var env = new HashMap<>(Map.of("PATH", root.resolve("n/bin").toString()));
            npmSettings.forEach((name, path) -> env.put(spelled.apply(name), path.toString()));
            assertEquals(expected, lockedHere(lock("npm", List.of("exec", "x"), env)), env.keySet().toString());
        }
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

    /**
     * JF-799: a folder uv's --directory or --project, or npm's --prefix, names that is not there yet is locked whole, as
     * a missing folder, so no fenced command makes it and fills it with a project of its own before the server's next
     * start; a missing folder above it is pinned. One that is there is not locked whole: only its project files are.
     */
    @Test
    void aMissingFolderTheDirectoryProjectOrPrefixOptionNamesIsLockedWhole() throws IOException {
        executable(root.resolve("bin/uv"), ELF);
        executable(root.resolve("bin/uvx"), ELF);
        executable(root.resolve("bin/npx"), ELF);
        var path = Map.of("PATH", root.resolve("bin").toString());
        var directory = root.resolve("later/directory");
        var project = root.resolve("later-project");
        var prefix = root.resolve("later-prefix");
        var there = Files.createDirectories(root.resolve("there"));

        var uv = lock("uv", List.of("--directory", directory.toString(), "run", "server.py"), path);
        var uvx = lock("uvx", List.of("--project=" + project, "tool"), path);
        var npx = lock("npx", List.of("--prefix", prefix.toString(), "-y", "pkg"), path);
        var existing = lock("uv", List.of("--directory", there.toString(), "--project", there.toString(), "run", "x.py"),
                path);

        assertEquals(List.of(new LockedPath(directory, Shape.MISSING_FOLDER)), lockedAt(uv, directory));
        assertTrue(pinnedHere(uv).contains(root.resolve("later")), "the missing folder above: " + pinnedHere(uv));
        assertEquals(List.of(new LockedPath(project, Shape.MISSING_FOLDER)), lockedAt(uvx, project));
        assertEquals(List.of(new LockedPath(prefix, Shape.MISSING_FOLDER)), lockedAt(npx, prefix));
        assertEquals(List.of(), lockedAt(existing, there));
        assertEquals(uvProjectAbsent(there), lockedIn(existing, there));
    }

    /** The locked path at {@code path} itself, as a list: none where nothing is locked there. */
    private static List<LockedPath> lockedAt(ProgramLock lock, Path path) {
        return lock.locked().stream().filter(l -> l.path().equals(path)).toList();
    }

    /**
     * JF-799: the operator ruled that a server whose command is a shell given a command line is not loosened, since the
     * lock reads the shell as the program and not the line. Such a shell is told apart, -c alone or in a cluster, after
     * options that take a value, as fish's --command and -C and their shortened forms, pwsh's -Command in any case and
     * nu's --commands, under env and through a link of another name, from a shell running a script, whose own arguments
     * may say -c, and from a program that is no shell. An option's value given in its own word or in the rest of its
     * cluster is read both ways. env's options are read as getopt reads them, clusters and shortened long options too,
     * and its -S string as macOS 27.3's env split it, quotes, escapes and a comment included. A -S string naming a
     * variable counts as a command line whatever env's assignments, -u and -i do, since the platforms' envs apply those
     * in a different order and the server also takes variables from JClaw's own environment; as does an option word after
     * an assignment, which macOS 27.2's env ran as the program and uutils 0.10.0's env read as an option, and, since
     * JF-859, whatever else of env's words is not read exactly. The fish rows are
     * as fish 4.2.1 ran them, the bash, zsh and dash ones as macOS 27.2's shells did.
     */
    @Test
    void aShellGivenACommandLineIsToldApartFromAShellRunningAScript() throws IOException {
        var bash = executable(root.resolve("bin/bash"), ELF);
        for (var name : List.of("sh", "fish", "env", "node")) executable(root.resolve("bin").resolve(name), ELF);
        Files.createSymbolicLink(root.resolve("bin/run"), bash);
        Files.createSymbolicLink(root.resolve("bin/-S"), bash);
        var env = Map.of("PATH", root.resolve("bin").toString(), "JF799_SHELL", "bash", "JF799_PREFIX", "node-");
        var cases = new LinkedHashMap<List<String>, Boolean>();
        cases.put(List.of("sh", "-c", "node /srv/x.js"), true);
        cases.put(List.of("bash", "-lc", "node /srv/x.js"), true);
        cases.put(List.of(bash.toString(), "-o", "pipefail", "--rcfile", "/srv/rc", "-eo", "nounset", "-c", "x"), true);
        cases.put(List.of("/nonexistent-jf799/zsh", "-c", "x"), true);
        cases.put(List.of("fish", "--command=node /srv/x.js"), true);
        cases.put(List.of("env", "PATH=/usr/bin", "-u", "HOME", "--", "bash", "-c", "x"), true);
        cases.put(List.of("env", "-S", "LANG=C sh -c x"), true);
        cases.put(List.of("run", "-c", "x"), true);
        cases.put(List.of("bash", "-ox", "pipefail", "-c", "x"), true);
        cases.put(List.of("dash", "-xo", "vi", "+o", "nolog", "-c", "x"), true);
        cases.put(List.of("zsh", "--emulate", "sh", "-c", "x"), true);
        cases.put(List.of("mksh", "-T", "/dev/ttyp1", "-c", "x"), true);
        cases.put(List.of("tcsh", "-fc", "x"), true);
        cases.put(List.of("fish", "-C", "node /srv/x.js", "/srv/x.fish"), true);
        cases.put(List.of("fish", "--ini=node /srv/x.js", "/srv/x.fish"), true);
        cases.put(List.of("fish", "--comm", "x"), true);
        cases.put(List.of("fish", "-d", "all", "-o", "/tmp/log", "-c", "x"), true);
        cases.put(List.of("fish", "--features", "qmark-noglob", "--debug-stack-frames", "3", "-c", "x"), true);
        cases.put(List.of("pwsh", "-NoProfile", "-ExecutionPolicy", "Bypass", "-Command", "x"), true);
        cases.put(List.of("pwsh", "-ec", "eAA="), true);
        cases.put(List.of("pwsh", "-wd", "/srv", "-CWA", "x"), true);
        cases.put(List.of("nu", "--commands", "x"), true);
        cases.put(List.of("nu", "-n", "-e", "x"), true);
        cases.put(List.of("elvish", "-c", "x"), true);
        cases.put(List.of("zsh", "-oerrexit", "-c", "x"), true);
        cases.put(List.of("fish", "-dall", "-c", "x"), true);
        cases.put(List.of("mksh", "-T/dev/ttyp1", "-c", "x"), true);
        cases.put(List.of("ksh93", "-R", "/tmp/db", "-c", "x"), true);
        cases.put(List.of("yash", "--profile", "/tmp/p", "-c", "x"), true);
        cases.put(List.of("lksh", "-c", "x"), true);
        cases.put(List.of("hush", "-c", "x"), true);
        cases.put(List.of("rc", "-c", "x"), true);
        cases.put(List.of("env", "env", "bash", "-c", "x"), true);
        cases.put(List.of("env", "-iS", "bash -c x"), true);
        cases.put(List.of("env", "--ch", "/tmp", "bash", "-c", "x"), true);
        cases.put(List.of("env", "--split", "sh -c x"), true);
        cases.put(List.of("env", "-S", "'bash' \"-c\" x"), true);
        cases.put(List.of("env", "-S", "${JF799_SHELL} -c x"), true);
        cases.put(List.of("env", "-S", "bash\\_-c\\_x"), true);
        cases.put(List.of("env", "-S", "'node' -c x.js"), false);
        cases.put(List.of("env", "--split-string bash -c x"), true);
        cases.put(List.of("env", "-S", "node \"a \\\"b\" 'c\\d' \\#e #${JF799_SHELL}"), false);
        cases.put(List.of("env", "-S", "# a comment\nbash -c x"), true);
        cases.put(List.of("env", "-S", "node '${JF799_SHELL}'"), false);
        cases.put(List.of("env", "-S", "node \\d"), true);
        cases.put(List.of("env", "-S", "node 'open"), true);
        cases.put(List.of("env", "-S", "-S node"), true);
        cases.put(List.of("env", "-f", "/srv/.env", "node"), true);
        cases.put(List.of("env", "--default-signal=PIPE", "-v", "node", "-c", "x.js"), false);
        cases.put(List.of("genv", "bash", "-c", "x"), true);
        cases.put(List.of("/usr/bin/gnuenv", "bash", "-c", "x"), true);
        cases.put(List.of("gnuenv", "-S", "${JF799_SHELL} -c x"), true);
        cases.put(List.of("uu-env", "bash", "-c", "x"), true);
        cases.put(List.of("uenv", "bash", "-c", "x"), true);
        cases.put(List.of("gnuenv", "node", "-c", "x.js"), false);
        cases.put(List.of("env", "--", "-", "bash", "-c", "x"), true);
        cases.put(List.of("env", "--sp=node", "bash", "-c", "x"), true);
        cases.put(List.of("env", "--split=node", "bash", "-c", "x"), true);
        cases.put(List.of("env", "-iS", "node", "bash", "-c", "x"), true);
        cases.put(List.of("env", "-", "-S", "node", "x.js"), true);
        cases.put(List.of("env", "-u", "-S", "node", "x.js"), true);
        cases.put(List.of("env", "-S", "bash", "-S", "--norc -c x"), true);
        cases.put(List.of("env", "-", "node", "-c", "x.js"), false);
        cases.put(List.of("env", "-vS", "node -c x.js"), false);
        cases.put(List.of("env", "--split-string=node -c x.js"), false);
        cases.put(List.of("env", "JF799_TOOL=" + bash, "env", "-S", "${JF799_TOOL} -c x"), true);
        cases.put(List.of("env", "-u", "JF799_PREFIX", "-S", "${JF799_PREFIX}sh -c x"), true);
        cases.put(List.of("env", "-i", "-S", "${JF799_PREFIX}sh -c x"), true);
        cases.put(List.of("env", "JF799_TOOL=1", "-S", "-c", "x"), true);
        cases.put(List.of("sh", "/srv/x.sh", "-c", "settings"), false);
        cases.put(List.of("fish", "/srv/x.fish", "-c", "settings"), false);
        cases.put(List.of("pwsh", "-NoProfile", "/srv/x.ps1", "-c", "settings"), false);
        cases.put(List.of("pwsh", "-File", "/srv/x.ps1", "-Command", "settings"), false);
        cases.put(List.of("bash", "-e", "/srv/x.sh"), false);
        cases.put(List.of("bash", "--", "-c"), false);
        cases.put(List.of("sh"), false);
        cases.put(List.of("env"), false);
        cases.put(List.of("env", "A=1"), false);
        cases.put(List.of("node", "-c", "x.js"), false);
        cases.put(List.of("env", "node", "-c", "x.js"), false);
        var told = new LinkedHashMap<List<String>, Boolean>();
        for (var words : cases.keySet()) {
            told.put(words, LoosenedServerPrograms.startsACommandLine(
                    new Start(words.getFirst(), words.subList(1, words.size()), env, false), host()));
        }
        assertEquals(cases, told);
    }

    /**
     * An env {@code -S} string whose variable names itself would run env again forever; it is refused as a command
     * line, as any {@code -S} string naming a variable is, rather than holding the save.
     */
    @Test
    void anEnvStringWhoseVariableNamesItselfIsRefusedRatherThanReadForever() throws IOException {
        executable(root.resolve("bin/env"), ELF);
        var path = root.resolve("bin").toString();
        var again = Map.of("PATH", path, "JF799_LOOP", "env -S ${JF799_LOOP}");
        var growing = Map.of("PATH", path, "JF799_LOOP", "-S -S ${JF799_LOOP}");

        var told = assertTimeoutPreemptively(Duration.ofSeconds(10), () -> List.of(
                LoosenedServerPrograms.startsACommandLine(new Start("env", List.of("-S", "${JF799_LOOP}"), again, false),
                        host()),
                LoosenedServerPrograms.startsACommandLine(new Start("env", List.of("-S", "${JF799_LOOP}"), growing, false),
                        host())));

        assertEquals(List.of(true, true), told);
    }

    /**
     * A shell under another name is found where its start would find it: on JClaw's own PATH too for a server that runs
     * unfenced, which Java's process start searches, and on the PATH env sets, or names with -P, for the program it runs.
     */
    @Test
    void aShellUnderAnotherNameIsFoundWhereTheStartWouldFindIt() throws IOException {
        var bash = executable(root.resolve("shells/bash"), ELF);
        Files.createDirectories(root.resolve("jclaw-bin"));
        Files.createSymbolicLink(root.resolve("jclaw-bin/run-unfenced"), bash);
        Files.createDirectories(root.resolve("other"));
        Files.createSymbolicLink(root.resolve("other/run-other"), bash);
        executable(root.resolve("bin/env"), ELF);
        var env = Map.of("PATH", root.resolve("bin").toString());
        var withJclawPath = new Host(home, root.resolve("jclaw-bin").toString(), root);

        assertTrue(LoosenedServerPrograms.startsACommandLine(new Start("run-unfenced", List.of("-c", "x"), env, true),
                withJclawPath));
        assertFalse(LoosenedServerPrograms.startsACommandLine(new Start("run-unfenced", List.of("-c", "x"), env, false),
                withJclawPath));
        assertTrue(LoosenedServerPrograms.startsACommandLine(new Start("env", List.of("PATH=" + root.resolve("other"),
                "run-other", "-c", "x"), env, false), host()));
        assertTrue(LoosenedServerPrograms.startsACommandLine(new Start("env", List.of("-P", root.resolve("other").toString(),
                "run-other", "-c", "x"), env, false), host()));
        assertFalse(LoosenedServerPrograms.startsACommandLine(new Start("env", List.of("run-other", "-c", "x"), env, false),
                host()));
    }

    /**
     * npm's -C is its --prefix, and uv's UV_WORKING_DIRECTORY and UV_PROJECT its --directory and --project (npm 12.2.1,
     * uv 0.9.9): a missing folder each names is locked whole, and in one that is there each project file, as for the
     * options; and the package npx runs is the word after -C's folder, not the folder. npx hands the package every word
     * after it, -C included, where npm exec reads them as its own (npm 12.2.1).
     */
    @Test
    void npmsShortPrefixAndUvsEnvironmentNameFoldersAsTheirOptionsDo() throws IOException {
        executable(root.resolve("bin/uv"), ELF);
        executable(root.resolve("bin/uvx"), ELF);
        executable(root.resolve("bin/npx"), ELF);
        executable(root.resolve("bin/npm"), ELF);
        executable(root.resolve("bin/node"), ELF);
        var path = root.resolve("bin").toString();
        var prefix = root.resolve("later-prefix");
        var directory = root.resolve("later/directory");
        var project = root.resolve("later-project");
        var npmThere = Files.createDirectories(root.resolve("npm-there"));
        var uvThere = Files.createDirectories(root.resolve("uv-there"));

        var npx = lock("npx", List.of("-C", prefix.toString(), "-y", "pkg"), Map.of("PATH", path));
        var npxThere = lock("npx", List.of("-C", npmThere.toString(), "pkg"), Map.of("PATH", path));
        var uv = lock("uv", List.of("run", "server.py"), Map.of("PATH", path, "UV_WORKING_DIRECTORY", directory.toString()));
        var uvx = lock("uvx", List.of("tool"), Map.of("PATH", path, "UV_PROJECT", project.toString()));
        var uvxThere = lock("uvx", List.of("tool"), Map.of("PATH", path, "UV_PROJECT", uvThere.toString()));
        var output = root.resolve("later-output");
        var npxPackages = lock("npx", List.of("-y", "pkg", "-C", output.toString()), Map.of("PATH", path));
        var npmExec = lock("npm", List.of("exec", "pkg", "-C", output.toString()), Map.of("PATH", path));

        assertEquals(List.of(new LockedPath(prefix, Shape.MISSING_FOLDER)), lockedAt(npx, prefix));
        assertEquals(List.of(absent(root.resolve("bin/pkg"))), lockedAt(npx, root.resolve("bin/pkg")));
        assertEquals(npmProjectAbsent(npmThere), lockedIn(npxThere, npmThere));
        assertEquals(List.of(new LockedPath(directory, Shape.MISSING_FOLDER)), lockedAt(uv, directory));
        assertEquals(List.of(new LockedPath(project, Shape.MISSING_FOLDER)), lockedAt(uvx, project));
        assertEquals(uvxProjectAbsent(uvThere), lockedIn(uvxThere, uvThere));
        assertEquals(List.of(), lockedAt(npxPackages, output), "npx hands the package its own -C");
        assertEquals(List.of(new LockedPath(output, Shape.MISSING_FOLDER)), lockedAt(npmExec, output),
                "npm exec reads -C after the package as its own");
    }

    /**
     * npx's own words end at its package only where each option ahead of it is one npx is known to read: npm 12.2.1's
     * npx gives an option it does not list as a switch the next word unless that word starts with -, so a later
     * --prefix is still its own.
     */
    @Test
    void npxsPrefixIsFoundPastAnOptionItsReaderDoesNotKnow() throws IOException {
        executable(root.resolve("bin/npx"), ELF);
        executable(root.resolve("bin/node"), ELF);
        var path = Map.of("PATH", root.resolve("bin").toString());
        var afterUnknown = root.resolve("after-unknown");
        var afterBareValue = root.resolve("after-bare-value");

        var unknown = lock("npx", List.of("--some-new-flag", "value", "--prefix", afterUnknown.toString(), "pkg"), path);
        var bare = lock("npx", List.of("--registry", "--prefix", afterBareValue.toString(), "pkg"), path);

        assertEquals(List.of(List.of(new LockedPath(afterUnknown, Shape.MISSING_FOLDER)),
                        List.of(new LockedPath(afterBareValue, Shape.MISSING_FOLDER))),
                List.of(lockedAt(unknown, afterUnknown), lockedAt(bare, afterBareValue)));
    }

    /** uv's own options in the server's arguments move its files and pick its Python, and the lock follows them. */
    @Test
    void uvsFilesAreLockedWhereTheServersArgumentsPutThem() throws IOException {
        executable(root.resolve("uv/bin/uvx"), ELF);
        var python = executable(root.resolve("py/bin/python3"), ELF);
        var named = executable(root.resolve("named/bin/python3"), ELF);
        var cache = Files.createDirectories(root.resolve("uv-cache"));
        // Not there: a file an argument names is locked whatever its option.
        var config = root.resolve("uv-settings.toml");
        var project = Files.createDirectories(root.resolve("project"));

        var lock = lock("uvx", List.of("--cache-dir=" + cache, "--config-file", config.toString(), "--project",
                project.toString(), "--python", python.toString(), "tool"), Map.of("PATH", root.resolve("uv/bin").toString(),
                "UV_PYTHON", named.toString()));

        // The cache and settings the options name, the default cache besides, which a command's own option cannot
        // move; the Pythons --python and UV_PYTHON name, installation and all; and uv's project files in the working
        // folder and the one --project names. PATH holds neither python3 nor python, so each is refused in its folder.
        assertEquals(concat(concat(List.of(present(root.resolve("uv")), present(cache),
                        new LockedPath(home.resolve(".cache/uv"), Shape.MISSING_FOLDER),
                        new LockedPath(home.resolve(".local/share/uv"), Shape.MISSING_FOLDER),
                        new LockedPath(home.resolve(".config/uv"), Shape.MISSING_FOLDER), missingFile(config),
                        present(root.resolve("py")), present(root.resolve("named"))), uvxProjectAbsent(root)),
                        uvxProjectAbsent(project)),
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
                        missingFile(ahead.resolve("python"))), uvxProjectAbsent(root)),
                lockedHere(lock));
    }

    private static final String REFUSED = "refused";

    /**
     * JF-799: the operator ruled that a uv run, uvx, uv tool run or uv run, is loosened only where an absolute path names
     * its Python: --python or -p in each spelling uv 0.9.9 and 0.13.7 took (its own word, after =, attached, and ending
     * a cluster), or UV_PYTHON where uv's options name none, since they override it. A version, a name, a relative path,
     * an empty value and no request leave the pick to uv. A word after the program uv runs is that program's. An option
     * this does not know, ahead of the request, leaves where uv's options end unknown; one after it changes nothing,
     * since uv refused a second request. Through env only --python counts, since env's own assignments may change
     * UV_PYTHON. uv's program is the file the command leads to, since uv 0.9.9's uv run through a link named uvx acted as
     * uv, or else the name it is called by, on which a shim such as mise's dispatches.
     */
    @Test
    void aUvRunsPythonCountsOnlyWhereAnAbsolutePathNamesIt() throws IOException {
        var uvx = executable(root.resolve("uv/bin/uvx"), ELF);
        Files.createDirectories(root.resolve("bin"));
        Files.createSymbolicLink(root.resolve("bin/runner"), uvx);
        var py = "/opt/jf799/bin/python3";
        var path = root.resolve("bin") + ":" + root.resolve("uv/bin");
        var plain = Map.of("PATH", path);
        var named = Map.of("PATH", path, "UV_PYTHON", py);
        var version = Map.of("PATH", path, "UV_PYTHON", "3.13");
        Files.createDirectories(root.resolve("alias"));
        Files.createSymbolicLink(root.resolve("alias/uvx"), executable(root.resolve("uv/bin/uv"), ELF));
        var swapped = Map.of("PATH", root.resolve("alias").toString());
        Files.createDirectories(root.resolve("shims"));
        Files.createSymbolicLink(root.resolve("shims/uv"), executable(root.resolve("mise/bin/mise"), ELF));
        var shimmed = Map.of("PATH", root.resolve("shims").toString());
        var cases = new LinkedHashMap<Start, String>();
        cases.put(uvStart(plain, "uvx", "tool"), REFUSED);
        cases.put(uvStart(plain, "uvx", "--python", "3.13", "tool"), REFUSED);
        cases.put(uvStart(plain, "uvx", "--python", "python3.13", "tool"), REFUSED);
        cases.put(uvStart(plain, "uvx", "--python", "cpython@3.13", "tool"), REFUSED);
        cases.put(uvStart(plain, "uvx", "--python", "bin/python3", "tool"), REFUSED);
        cases.put(uvStart(plain, "uvx", "--python=", "tool"), REFUSED);
        cases.put(uvStart(plain, "uvx", "tool", "--python", py), REFUSED);
        cases.put(uvStart(plain, "uvx", "--python", py, "tool"), py);
        cases.put(uvStart(plain, "uvx", "--python=" + py, "tool"), py);
        cases.put(uvStart(plain, "uvx", "-p", py, "tool"), py);
        cases.put(uvStart(plain, "uvx", "-p" + py, "tool"), py);
        cases.put(uvStart(plain, "uvx", "-p=" + py, "tool"), py);
        cases.put(uvStart(plain, "uvx", "-qp", py, "tool"), py);
        cases.put(uvStart(plain, "uvx", "-qvp" + py, "tool"), py);
        cases.put(uvStart(plain, "uvx", "-qp=" + py, "tool"), py);
        cases.put(uvStart(plain, "uvx", "--from", "git+https://example.com/x", "--with", "mcp", "-n", "-p", py, "tool"),
                py);
        cases.put(uvStart(plain, "uvx", "-wp", py, "tool"), REFUSED);
        cases.put(uvStart(plain, "uvx", "--python-platform", "linux", "-p", py, "tool"), py);
        cases.put(uvStart(plain, "uvx", "--python-preference", "only-managed", "tool"), REFUSED);
        cases.put(uvStart(plain, "uvx", "--torch-backend", "cpu", "--lfs", "-p", py, "tool"), py);
        cases.put(uvStart(plain, "uv", "run", "--upgrade-group", "dev", "--system-certs", "server.py", "-p", py), REFUSED);
        cases.put(uvStart(plain, "uvx", "-p", py, "--python", "3.13", "tool"), py);
        cases.put(uvStart(plain, "uvx", "--jf799-flag", "-p", py, "tool"), "unknown --jf799-flag");
        cases.put(uvStart(plain, "uvx", "-Zp" + py, "tool"), "unknown -Z");
        cases.put(uvStart(plain, "uvx", "--jf799-option=x", "-p", py, "tool"), "unknown --jf799-option");
        cases.put(uvStart(plain, "uvx", "-p", py, "--jf799-flag", "tool"), py);
        cases.put(uvStart(plain, "uvx", "--", "--python", py), REFUSED);
        cases.put(uvStart(plain, "uv", "run", "--python", py, "server.py"), py);
        cases.put(uvStart(plain, "uv", "--directory", "/srv/x", "run", "-p", py, "server.py"), py);
        cases.put(uvStart(plain, "uv", "--directory", "/srv/x", "run", "server.py"), REFUSED);
        cases.put(uvStart(plain, "uv", "run", "server.py", "-p", py), REFUSED);
        cases.put(uvStart(plain, "uv", "tool", "run", "-p", py, "tool"), py);
        cases.put(uvStart(plain, "uv", "-q", "tool", "-v", "uvx", "--python=" + py, "tool"), py);
        cases.put(uvStart(plain, "uv", "tool", "install", "tool"), "no uv run");
        cases.put(uvStart(plain, "uv", "pip", "install", "x"), "no uv run");
        cases.put(uvStart(plain, "uv", "--jf799-flag", "run", "-p", py, "server.py"), "unknown --jf799-flag");
        cases.put(uvStart(plain, "env", "uvx", "-p", py, "tool"), py);
        cases.put(uvStart(plain, "env", "-u", "HOME", "runner", "--python", py, "tool"), py);
        cases.put(uvStart(plain, "runner", "tool"), REFUSED);
        cases.put(uvStart(plain, "node", "server.js"), "no uv run");
        cases.put(uvStart(plain, "npx", "-y", "pkg"), "no uv run");
        cases.put(uvStart(named, "uvx", "tool"), py);
        cases.put(uvStart(named, "uvx", "-p", "3.13", "tool"), REFUSED);
        cases.put(uvStart(named, "env", "uvx", "tool"), REFUSED);
        cases.put(uvStart(version, "uvx", "tool"), REFUSED);
        cases.put(uvStart(version, "uvx", "-p", py, "tool"), py);
        cases.put(uvStart(swapped, "uvx", "run", "--python", py, "server.py"), py);
        cases.put(uvStart(shimmed, "uv", "run", "-p", py, "server.py"), py);
        cases.put(uvStart(shimmed, "uv", "run", "server.py"), REFUSED);
        var told = new LinkedHashMap<Start, String>();
        for (var start : cases.keySet()) told.put(start, reading(LoosenedServerPrograms.uvPython(start, host())));
        assertEquals(cases, told);
    }

    private static Start uvStart(Map<String, String> env, String... words) {
        return new Start(words[0], List.of(words).subList(1, words.length), env, false);
    }

    private static String reading(LoosenedServerPrograms.@Nullable UvPython python) {
        if (python == null) return "no uv run";
        if (python.unknownOption() != null) return "unknown " + python.unknownOption();
        return python.path() == null ? REFUSED : python.path();
    }

    /**
     * JF-799: the Python a uv run names by its absolute path is locked as the server's program is, installation and all,
     * in a spelling of -p the lock's own reading of uv's files missed, and through env; and for a folder, which uv runs
     * from its bin/python3 or bin/python, each of those with the installation it leads to.
     */
    @Test
    void thePythonAUvRunNamesIsLockedAsTheServersProgramIs() throws IOException {
        executable(root.resolve("uv/bin/uvx"), ELF);
        var python = executable(root.resolve("py/bin/python3"), ELF);
        var base = executable(root.resolve("base/bin/python3.10"), ELF);
        Files.createDirectories(root.resolve("venv/bin"));
        Files.createSymbolicLink(root.resolve("venv/bin/python3"), base);
        var path = Map.of("PATH", root.resolve("uv/bin").toString());

        var cluster = lock("uvx", List.of("-qp" + python, "tool"), path);
        var throughEnv = lock("env", List.of("uvx", "--python=" + python, "tool"), path);
        var folder = lock("uvx", List.of("--python", root.resolve("venv").toString(), "tool"), path);

        assertEquals(List.of(List.of(present(root.resolve("py"))), List.of(present(root.resolve("py"))),
                        List.of(present(root.resolve("venv"))), List.of(present(root.resolve("base")))),
                List.of(lockedAt(cluster, root.resolve("py")), lockedAt(throughEnv, root.resolve("py")),
                        lockedAt(folder, root.resolve("venv")), lockedAt(folder, root.resolve("base"))));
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
        var scripts = IntStream.rangeClosed(0, 5).mapToObj(i -> root.resolve("c" + i + "/s" + i)).toList();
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
     * and tabs, ends the line at a {@code #} (measured on macOS 27.3), and starts no cut line. Neither strips a carriage
     * return.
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

        assertEquals(List.of("/usr/bin/env", "python3#x"), interpreter(env + "python3#x\n", false));
        assertEquals(List.of("/usr/bin/env", "python3"), interpreter(env + "python3#x\n", true));
        assertEquals(List.of("/bin/echo"), interpreter("#!/bin/echo#" + "x".repeat(600), true));

        var newlineAtTheLimit = env + "q".repeat(255 - env.length()) + "\n";
        assertEquals(List.of("/usr/bin/env", "q".repeat(255 - env.length())), interpreter(newlineAtTheLimit, false));
        assertEquals(List.of(), interpreter("echo no shebang\n", false));
    }

    /**
     * env runs its program from the {@code PATH} the line sets, from {@code -P}'s on macOS, from execvp's default once the
     * line clears or unsets {@code PATH}, and from the folder {@code -C} names, as the kernel splits the line (measured
     * on macOS 27.2.1 and Linux 7.0.14). {@code -P}'s folders stand over a {@code PATH=} and {@code -i} (measured on macOS
     * 27.3). A {@code PATH} built from a variable is not read exactly (JF-859), and its {@code $} is marked, told apart
     * from an escaped one. On Linux an assignment alone is one argument, which names no program.
     */
    @Test
    void anEnvLineNamesWhereEnvLooksForItsProgram() {
        var env = "#!/usr/bin/env ";
        for (var mac : List.of(true, false)) {
            var on = "mac=" + mac;
            assertEquals(new EnvLine("/usr/bin/env", "node", "/t", null, true), envLine(env + "-S PATH=/t node\n", mac), on);
            assertEquals(new EnvLine("/usr/bin/env", "node", "/t:\0${PATH}", null, false),
                    envLine(env + "-S PATH=/t:${PATH} node\n", mac), on);
            assertEquals(new EnvLine("/usr/bin/env", "node", "/t:${PATH}", null, true),
                    envLine(env + "-S PATH=/t:\\${PATH} node\n", mac), on);
            assertEquals(new EnvLine("/usr/bin/env", "node", "/usr/bin:/bin", null, true), envLine(env + "-S -i node\n", mac), on);
            assertEquals(new EnvLine("/usr/bin/env", "node", "/t", null, true), envLine(env + "-S -i PATH=/t node\n", mac), on);
            assertEquals(new EnvLine("/usr/bin/env", "node", "/usr/bin:/bin", null, true),
                    envLine(env + "-S -u PATH node\n", mac), on);
            assertEquals(new EnvLine("/usr/bin/env", "node", "/usr/bin:/bin", null, true),
                    envLine(env + "-S --unset=PATH node\n", mac), on);
            assertEquals(new EnvLine("/usr/bin/env", "node", null, null, true), envLine(env + "-S -u HOME node\n", mac), on);
            assertEquals(new EnvLine("/usr/bin/env", "sub/tool", null, "/c", true), envLine(env + "-S -C /c sub/tool\n", mac), on);
            assertEquals(new EnvLine("/usr/bin/env", "sub/tool", null, "/c", true),
                    envLine(env + "-S --chdir=/c sub/tool\n", mac), on);
        }
        assertEquals(new EnvLine("/usr/bin/env", "node", "/t", null, true), envLine(env + "PATH=/t node\n", true));
        for (var words : List.of("-P /t node", "-P /t PATH=/u node", "-P /t -i node", "-i -P /t node")) {
            assertEquals(new EnvLine("/usr/bin/env", "node", "/t", null, true), envLine(env + words + "\n", true), words);
        }
        assertEquals(new EnvLine("/usr/bin/env", null, "/t node", null, false), envLine(env + "PATH=/t node\n", false));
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

    /**
     * JF-1483: a {@code $PATH} a {@code #!} line single-quotes or escapes in env's {@code -S} string is a folder's name to
     * every env; one env expands stands for the {@code PATH} it inherits.
     */
    @Test
    void aShebangLinesPathVariableIsExpandedOnlyWhereEnvExpandsIt() throws IOException {
        var env = executable(root.resolve("sys/bin/env"), ELF);
        var own = root.resolve("own");
        var ownNode = executable(own.resolve("node"), ELF);
        var node = executable(root.resolve("tools/node"), ELF);
        var script = root.resolve("srv/server");
        var literally = List.of(missingFile(root.resolve("$PATH/node")), present(ownNode));
        var cases = new LinkedHashMap<String, List<LockedPath>>();
        cases.put("PATH='$PATH:" + own + "' node", literally);
        cases.put("PATH=\\$PATH:" + own + " node", literally);
        cases.put("PATH=${PATH}:" + own + " node", List.of(present(node)));

        var expected = new LinkedHashMap<String, List<LockedPath>>();
        var locked = new LinkedHashMap<String, List<LockedPath>>();
        for (var line : cases.entrySet()) {
            executable(script, "#!" + env + " -S " + line.getKey() + "\n");
            expected.put(line.getKey(), concat(List.of(present(script), present(root.resolve("sys"))), line.getValue()));
            locked.put(line.getKey(), lockedHere(lock(script.toString(), List.of(), Map.of("PATH", node.getParent().toString()))));
        }
        assertEquals(expected, locked);
    }

    /**
     * JF-859: {@code -P}'s folders find env's own program and nothing after it: what that program starts is looked up on
     * the {@code PATH} it inherits, the server's or the one the line sets, and never on a {@code PATH} {@code -i} cleared
     * (each measured on macOS 27.3, whose env alone has {@code -P}). So the interpreter its own env line names is locked
     * there with its name in each folder ahead, and so are the node npm takes its global packages from and uv's Python.
     */
    @Test
    void whatAProgramEnvFindsInItsOwnFoldersStartsIsLockedOnThePathItInherits() throws IOException {
        var env = executable(root.resolve("sys/bin/env"), ELF);
        var found = root.resolve("found");
        var starter = executable(found.resolve("starter"), "#!" + env + " run\n");
        for (var name : List.of("npx", "uv", "node", "python3", "python", "run")) executable(found.resolve(name), ELF);
        var ahead = Files.createDirectories(root.resolve("ahead"));
        var empty = Files.createDirectories(root.resolve("empty"));
        var building = executable(found.resolve("building"), "#!" + env + " -S PATH=" + empty + ":${PATH} run\n");
        var node = executable(root.resolve("nodejs/bin/node"), ELF);
        var own = root.resolve("own");
        for (var folder : List.of(node.getParent(), own)) {
            for (var name : List.of("run", "python3", "python")) executable(folder.resolve(name), ELF);
        }
        var script = root.resolve("srv/server");
        var path = Map.of("PATH", ahead + ":" + node.getParent());
        var inherited = List.of(missingFile(ahead.resolve("run")), present(root.resolve("nodejs")));
        var cases = new LinkedHashMap<String, List<LockedPath>>();
        cases.put("-S -P " + found + " starter", inherited);
        cases.put("-S -P" + found + " starter", inherited);
        cases.put("-S -P " + found + " PATH=" + own + " starter", List.of(present(own.resolve("run"))));
        cases.put("-S -i -P " + found + " starter", List.of());
        cases.put("-S PATH=" + found + " starter", List.of(present(found.resolve("run"))));

        var expected = new LinkedHashMap<String, List<LockedPath>>();
        var locked = new LinkedHashMap<String, List<LockedPath>>();
        cases.forEach((line, started) -> expected.put(line, concat(List.of(present(script), present(root.resolve("sys")),
                present(starter)), started)));
        for (var line : cases.keySet()) {
            executable(script, "#!" + env + " " + line + "\n");
            locked.put(line, lockedHere(lock(script.toString(), List.of(), path)));
        }
        assertEquals(expected, locked);

        executable(script, "#!" + env + " -S -P " + found + " building\n");
        assertEquals(concat(List.of(present(script), present(root.resolve("sys")), present(building),
                missingFile(empty.resolve("run"))), inherited), lockedHere(lock(script.toString(), List.of(), path)),
                "a PATH the program's own line builds from the one it inherits");

        for (var runner : List.of("npx", "uv")) {
            executable(script, "#!" + env + " -S -P " + found + " " + runner + " run --script\n");
            var byItsPath = new HashSet<>(commandLock(host(), path, found.resolve(runner).toString(), "run", "--script")
                    .locked());
            byItsPath.addAll(List.of(present(script), present(root.resolve("sys"))));
            assertEquals(byItsPath, Set.copyOf(lock(script.toString(), List.of(), path).locked()), runner);
        }
    }

    /** Each of {@code keys}, in their order, with the value {@code value} gives it. */
    private static <V> Map<String, V> each(Collection<String> keys, Function<String, V> value) {
        return keys.stream().collect(Collectors.toMap(Function.identity(), value, (_, last) -> last, LinkedHashMap::new));
    }

    /**
     * JF-859: the program an env line names is told only where every env that starts the line starts that one, and is
     * else {@code ?}: a {@code -S} string is split as macOS 27.3's env, GNU's 9.7 and uutils 0.10.0's split it, quotes,
     * escapes and a comment included, and one with a variable, an escape env refuses, an open quote or a second
     * {@code -S} is not; nor are an option none of them has, uutils' file of variables, an option after an assignment, a
     * line that names no program and one that names env again. macOS's kernel hands {@code -S} the next word alone, so a
     * quote around a blank is left open there, and a variable past the program is that program's own word. A later
     * {@code -S} is too where macOS's own env or GNU's starts the line there, and is not read for any other.
     */
    @Test
    void anEnvLinesProgramIsToldOnlyWhereEveryEnvStartsTheSameOne() {
        var cases = each(List.of("-S python3 -u", "-Spython3 -u", "-S'python3' -u", "-S \"py\"thon3", "-S python3\\_-u",
                "-S python3\\c -u", "-S \\_python3", "-vS python3", "-vvS python3", "-S python3 -S", "--split-string=python3 -u", "-S -- python3 -u",
                "-S - python3", "-S A=1 python3", "-S A='$x' python3", "-S -v --debug --default-signal=PIPE --ch /c python3",
                "-S python3\r"), _ -> List.of("python3", "python3"));
        cases.putAll(each(List.of("-S ${T} serve", "-S \"${T}\" serve", "-S $T", "-S \\python3", "-S \"python3", "-S 'python3",
                "-S python3\\", "-S python3\\ -u", "-S -S python3", "-S A=1 -u B python3", "-S -Z python3",
                "-S -- - python3", "-S - - python3", "-S - -- python3", "-S - -u B python3", "-iS python3", "-vvvS python3", "--split=python3", "-S --ig python3",
                "-S --jf859 python3", "-S -f /srv/env python3", "-S --file=/srv/env python3", "-S env python3",
                "-S /bin/env python3", "-S A=1", "-S", "-u", "", "-S \"\\c\" python3"), _ -> List.of("?", "?")));
        // Linux's kernel hands env the rest of the line as one word, macOS's each word of it.
        cases.put("-S python3 ${X}", List.of("python3", "?"));
        cases.put("-S \"my tool\" x", List.of("?", "my tool"));
        cases.put("-S my\\_tool x", List.of("my", "my"));
        cases.put("-S 'my\\_tool' x", List.of("my\\_tool", "my\\_tool"));
        cases.put("-S \"my\\_tool\" x", List.of("my tool", "my tool"));
        cases.put("-S \\$T\\'\\\" x", List.of("$T'\"", "$T'\""));
        cases.put("-S python3\\#x", List.of("?", "python3#x"));
        cases.put("--split-string python3 -u", List.of("python3", "python3"));
        cases.put("-i python3", List.of("python3", "?"));
        cases.put("env python3", List.of("?", "env python3"));

        assertEquals(cases, each(cases.keySet(), line -> Stream.of(true, false)
                .map(mac -> shebang("#!/usr/bin/env " + line + "\n", mac))
                .map(s -> s != null && s.exact() ? s.words().getFirst() : "?").toList()));

        var makes = new LinkedHashMap<String, Boolean>();
        makes.put("/usr/bin/env", true);
        makes.put("/opt/homebrew/bin/genv", true);
        makes.put("/usr/bin/gnuenv", true);
        makes.put("/opt/homebrew/bin/uu-env", false);
        makes.put("/opt/homebrew/bin/uenv", false);
        makes.put("/opt/tools/bin/env", false);
        for (var later : List.of("-S", "-S/srv/y.js", "-S${X}", "-vS x", "--split-string=x")) {
            assertEquals(makes, each(makes.keySet(), name ->
                    Objects.requireNonNull(shebang("#!" + name + " -S python3 " + later + "\n", true)).exact()), later);
        }
        assertTrue(Objects.requireNonNull(shebang("#!/opt/homebrew/bin/uu-env -S python3 -u\n", true)).exact());
    }

    /**
     * JF-859: the interpreter an env {@code -S} string names is locked as a plain {@code env python3} line's is, and its
     * name in each {@code PATH} folder ahead, however the line gives the string: in {@code -S}'s own word, after another
     * letter or a long option, quoted, or parted at {@code \_}. Each form started python3 in the dev image (uutils
     * 0.10.0), and each but the long option's on macOS 27.3, whose env has none.
     */
    @Test
    void anEnvSplitStringsInterpreterIsLockedAsAPlainEnvLinesIs() throws IOException {
        var env = executable(root.resolve("sys/bin/env"), ELF);
        var python = executable(root.resolve("py/python3"), ELF);
        var ahead = Files.createDirectories(root.resolve("ahead"));
        var script = root.resolve("srv/server");
        var path = Map.of("PATH", ahead + ":" + python.getParent());
        var locked = new LinkedHashMap<String, List<LockedPath>>();
        for (var words : List.of("python3", "-S python3 -u", "-Spython3 -u", "-vSpython3 -u", "--split-string=python3 -u",
                "-S 'python3' -u", "-S \"python3\" -u", "-S py'th'on3 -u", "-S python3\\_-u", "-S -- python3 -u",
                "-S LANG=C python3 -u")) {
            executable(script, "#!" + env + " " + words + "\n");
            locked.put(words, lockedHere(lock(script.toString(), List.of(), path)));
        }

        var plain = List.of(present(script), present(root.resolve("sys")), missingFile(ahead.resolve("python3")),
                present(python));
        var expected = new LinkedHashMap<String, List<LockedPath>>();
        locked.keySet().forEach(words -> expected.put(words, plain));
        assertEquals(expected, locked);
    }

    /**
     * JF-859: a script whose env line is not read exactly is named, as the server's command or as the interpreter another
     * names, and what the line's words name stays locked, for a server that starts from it already: here a node on the
     * folder it puts ahead of the server's {@code PATH}. A script whose line is read exactly is not named.
     */
    @Test
    void aScriptWhoseEnvLineCannotBeReadIsNamedAndKeepsTheLockOnWhatItsWordsName() throws IOException {
        var env = executable(root.resolve("sys/bin/env"), ELF);
        var node = executable(root.resolve("tools/node"), ELF);
        var plain = executable(root.resolve("srv/plain"), "#!" + env + " -S node --stdio\n");
        var variable = executable(root.resolve("srv/variable"), "#!" + env + " -S PATH=" + root.resolve("own")
                + ":${PATH} node\n");
        var through = executable(root.resolve("srv/through"), "#!" + variable + "\n");
        Files.createDirectories(root.resolve("own"));
        var path = Map.of("PATH", node.getParent().toString());

        assertEquals(List.of(List.of(), List.of(variable), List.of(variable)), Stream.of(plain, variable, through)
                .map(s -> LoosenedServerPrograms.unreadScripts(new Start(s.toString(), List.of(), path, false), host()))
                .toList());
        assertEquals(List.of(present(variable), present(root.resolve("sys")), missingFile(root.resolve("own/node")),
                present(node)), lockedHere(lock(variable.toString(), List.of(), path)));

        var dash = executable(root.resolve("srv/dash"), "#!" + env + " -S -- - PATH=" + node.getParent() + " node\n");
        assertEquals(List.of(dash), LoosenedServerPrograms.unreadScripts(new Start(dash.toString(), List.of(), Map.of(),
                false), host()));
        assertEquals(List.of(present(dash), present(root.resolve("sys")), present(node)),
                lockedHere(lock(dash.toString(), List.of(), Map.of())));
    }

    /**
     * JF-859: what a script's {@code #!} line runs is told as the same words are as the server's own command: a shell
     * given a command line, one a link names or the line's own {@code PATH} finds too, and a uv run whose Python no
     * absolute path names. The words the server gives the script stay the script's. It is told alike where the script is
     * the server's command, where it is the interpreter another script names, and behind an env the server's command is.
     */
    @Test
    void whatAScriptsLineRunsIsToldAsTheServersOwnCommandIs() throws IOException {
        var bin = root.resolve("bin");
        for (var name : List.of("bash", "env", "fish", "node", "python3", "uv", "uvx")) executable(bin.resolve(name), ELF);
        Files.createSymbolicLink(Files.createDirectories(root.resolve("links")).resolve("run"), bin.resolve("bash"));
        var py = "/opt/jf859/bin/python3";
        var cases = new LinkedHashMap<String, String>();
        cases.put("bash -c", COMMAND_LINE);
        cases.put("bash -ec", COMMAND_LINE);
        cases.put("bash -e", NEITHER);
        cases.put("bash", NEITHER);
        cases.put("../links/run -c", COMMAND_LINE);
        cases.put("env bash", NEITHER);
        cases.put("env -S bash -e", NEITHER);
        cases.put("env -S bash -c \"node /srv/x.js\"", COMMAND_LINE);
        cases.put("env -S PATH=" + root.resolve("links") + " run -c x", COMMAND_LINE);
        cases.put("env -S run -c x", NEITHER);
        cases.put("env -S fish --command", COMMAND_LINE);
        cases.put("env python3", NEITHER);
        cases.put("env -S node --flag", NEITHER);
        cases.put("uv run", REFUSED);
        cases.put("env -S uv run --script", REFUSED);
        cases.put("env -S uv run --python 3.13 --script", REFUSED);
        cases.put("env -S uvx --from pkg tool", REFUSED);
        cases.put("env -S uv run --jf859-flag --script", "unknown --jf859-flag");
        cases.put("env -S uv run --python " + py + " --script", py);
        cases.put("env -S uv run -qp" + py, py);
        cases.put("env -S uv tool install tool", NEITHER);
        var script = root.resolve("srv/server");
        var through = executable(root.resolve("srv/through"), "#!" + script + "\n");
        var given = List.of("-c", "settings", "--python", py);
        var path = Map.of("PATH", bin.toString());
        var starts = List.of(new Start(script.toString(), given, path, false),
                new Start(through.toString(), given, path, false),
                new Start("env", Stream.concat(Stream.of("LANG=C", script.toString()), given.stream()).toList(), path,
                        false));

        var expected = new LinkedHashMap<String, List<String>>();
        var told = new LinkedHashMap<String, List<String>>();
        for (var line : cases.keySet()) {
            executable(script, "#!" + bin + "/" + line + "\n");
            expected.put(line, Collections.nCopies(starts.size(), cases.get(line)));
            told.put(line, starts.stream().map(this::toldOf).toList());
        }
        assertEquals(expected, told);

        var setting = Map.of("PATH", bin.toString(), "UV_PYTHON", py);
        executable(script, "#!" + bin + "/uv run\n");
        assertEquals(py, toldOf(new Start(script.toString(), given, setting, false)), "UV_PYTHON names it for the line's uv");
        for (var words : List.of(List.of("LANG=C"), List.of("-u", "UV_PYTHON"))) {
            assertEquals(REFUSED, toldOf(new Start("env", Stream.of(words, List.of(script.toString()), given)
                    .flatMap(List::stream).toList(), setting, false)), "nor in a server's env " + words);
        }
        executable(script, "#!" + bin + "/env -S uv run\n");
        assertEquals(REFUSED, toldOf(new Start(script.toString(), given, setting, false)), "but not past env");
        var shim = executable(root.resolve("shims/uv"), "#!" + bin + "/env -S uvx tool\n");
        assertEquals(REFUSED, toldOf(new Start(shim.toString(), List.of("run", "--python", py), path, false)),
                "a uv run whose Python is named, by a script whose line is one whose Python is not");
    }

    /** JF-859: a line is told on the fourth interpreter a start leads to, as deep as they are locked, and not past it. */
    @Test
    void whatALineRunsIsToldAsDeepAsInterpretersAreFollowed() throws IOException {
        var bash = executable(root.resolve("bin/bash"), ELF);
        var scripts = IntStream.rangeClosed(0, 5).mapToObj(i -> root.resolve("c" + i + "/s" + i)).toList();
        executable(scripts.get(5), "#!" + bash + " -c\n");
        for (int i = 4; i >= 0; i--) executable(scripts.get(i), "#!" + scripts.get(i + 1) + "\n");

        assertEquals(List.of(COMMAND_LINE, NEITHER), Stream.of(scripts.get(1), scripts.getFirst())
                .map(first -> toldOf(new Start(first.toString(), List.of(), Map.of(), false))).toList());
    }

    private static final String COMMAND_LINE = "a shell given a command line";
    private static final String NEITHER = "no uv run";

    private String toldOf(Start start) {
        return LoosenedServerPrograms.startsACommandLine(start, host()) ? COMMAND_LINE
                : reading(LoosenedServerPrograms.uvPython(start, host()));
    }

    /**
     * JF-859: what a script's {@code #!} line has its program read is locked as it is where the same words are the
     * server's own command and arguments: a file an argument names, npm's and uv's caches, settings and project files,
     * where the line's own assignments and {@code -C} put them, and the Python a uv run names, for a folder its
     * {@code bin/python3}.
     */
    @Test
    void whatAScriptsLineNamesIsLockedAsTheServersOwnArgumentsAre() throws IOException {
        var env = executable(root.resolve("sys/bin/env"), ELF);
        for (var name : List.of("node", "npx", "uv")) executable(root.resolve("tools").resolve(name), ELF);
        var module = Files.writeString(Files.createDirectories(root.resolve("lib")).resolve("x.js"), "");
        var app = Files.createDirectories(root.resolve("app"));
        Files.writeString(app.resolve("near.js"), "");
        var base = executable(root.resolve("base/bin/python3.13"), ELF);
        Files.createDirectories(root.resolve("venv/bin"));
        Files.createSymbolicLink(root.resolve("venv/bin/python3"), base);
        var cache = root.resolve("line-cache").toString();
        var script = root.resolve("srv/server");
        var path = Map.of("PATH", root.resolve("tools").toString());
        var atRoot = host();
        var inApp = new Host(home, "/nonexistent-jf731", app);

        var lines = new LinkedHashMap<String, ProgramLock>();
        lines.put("-S node --require " + module, commandLock(atRoot, path, "node", "--require", module.toString()));
        lines.put("-S -C " + app + " node --require=near.js", commandLock(inApp, path, "node", "--require=near.js"));
        lines.put("-S -C " + app + " npx --userconfig=near.npmrc -y pkg", commandLock(inApp, path, "npx",
                "--userconfig=near.npmrc", "-y", "pkg"));
        lines.put("-S npm_config_cache=" + cache + " npx -y pkg", commandLock(atRoot,
                Map.of("PATH", path.get("PATH"), "npm_config_cache", cache), "npx", "-y", "pkg"));
        lines.put("-S UV_CACHE_DIR=" + cache + " uv run --python " + root.resolve("venv") + " --script", commandLock(atRoot,
                Map.of("PATH", path.get("PATH"), "UV_CACHE_DIR", cache), "uv", "run", "--python",
                root.resolve("venv").toString(), "--script"));
        lines.put("-S -C " + app + " uv run -p" + base, commandLock(inApp, path, "uv", "run", "-p" + base));

        var expected = new LinkedHashMap<String, Set<LockedPath>>();
        var locked = new LinkedHashMap<String, Set<LockedPath>>();
        lines.forEach((line, command) -> {
            var paths = new HashSet<>(command.locked());
            paths.addAll(List.of(present(script), present(root.resolve("sys"))));
            expected.put(line, paths);
        });
        for (var line : lines.keySet()) {
            executable(script, "#!" + env + " " + line + "\n");
            locked.put(line, Set.copyOf(lock(script.toString(), List.of(), path).locked()));
        }
        assertEquals(expected, locked);
        assertEquals(List.of(present(module)), lockedIn(lines.values().iterator().next(), module.getParent()),
                "a control: the same words as a command lock the module");

        executable(script, "#!" + env + " -S -C " + app + " node\n");
        assertEquals(List.of(present(app.resolve("near.js"))), lockedIn(lock(script.toString(), List.of("near.js"), path),
                app), "a file the server's own argument names is read from the line's folder");
    }

    private static ProgramLock commandLock(Host host, Map<String, String> env, String... words) {
        return LoosenedServerPrograms.lockFor(List.of(new Start(words[0], List.of(words).subList(1, words.length), env,
                false)), host);
    }

    /**
     * JF-859: env under another name is env on a {@code #!} line as in a server's own command: a link to it, and each name
     * packages install it under where the system has an env of its own. Its {@code -S} string's interpreter is locked, a
     * string it cannot be read from is named, and so is a line whose env runs such an env again; a shell given a command
     * line and a uv run are told past it.
     */
    @Test
    void anEnvUnderAnotherNameIsReadAsEnvOnAShebangLine() throws IOException {
        var env = executable(root.resolve("sys/bin/env"), ELF);
        var link = Files.createSymbolicLink(Files.createDirectories(root.resolve("links")).resolve("runner"), env);
        var python = executable(root.resolve("py/python3"), ELF);
        for (var name : List.of("bash", "uv")) executable(python.resolveSibling(name), ELF);
        var ahead = Files.createDirectories(root.resolve("ahead"));
        var script = root.resolve("srv/server");
        var path = Map.of("PATH", ahead + ":" + python.getParent() + ":" + link.getParent());
        var start = new Start(script.toString(), List.of(), path, false);
        var behind = List.of(missingFile(ahead.resolve("python3")), present(python));
        var envs = new LinkedHashMap<Path, List<LockedPath>>();
        envs.put(link, List.of(new LockedPath(link, Shape.LINK), present(root.resolve("sys"))));
        for (var name : List.of("genv", "gnuenv", "uu-env", "uenv")) {
            var other = executable(root.resolve("other").resolve(name), ELF);
            envs.put(other, List.of(present(other)));
        }

        for (var other : envs.entrySet()) {
            var name = other.getKey();
            executable(script, "#!" + name + " -S ${TOOL} x\n");
            assertEquals(List.of(script), LoosenedServerPrograms.unreadScripts(start, host()), name + " given a variable");
            executable(script, "#!" + env + " -S " + name + " -S ${TOOL}\n");
            assertEquals(List.of(script), LoosenedServerPrograms.unreadScripts(start, host()), name + " run by env");
            executable(script, "#!" + name + " -S bash -c x\n");
            assertEquals(COMMAND_LINE, toldOf(start), name + " given a shell's command line");
            executable(script, "#!" + name + " -S uv run --script\n");
            assertEquals(REFUSED, toldOf(start), name + " given a uv run");

            executable(script, "#!" + name + " -S python3 -u\n");
            assertEquals(List.of(), LoosenedServerPrograms.unreadScripts(start, host()), name + " given python3");
            assertEquals(concat(concat(List.of(present(script)), other.getValue()), behind),
                    lockedHere(lock(script.toString(), List.of(), path)), name + " given python3");
        }
    }

    /**
     * JF-859: macOS's kernel parts a {@code #!} line's words, and uutils' env then splits a {@code -S} word after the
     * string that named the program, where macOS's env and GNU's hand it to the program (measured with uutils 0.10.0 and
     * GNU's 9.7 given the words so parted). So such a line is read exactly only for macOS's own env and for GNU's, by its
     * file's name, and not for uutils' or an env of unknown make, as Homebrew's {@code uubin/env}, a link to its one
     * program for all of uutils.
     */
    @Test
    @EnabledOnOs(OS.MAC)
    void aSplitStringAfterTheProgramIsReadOnlyForAnEnvThatHandsItOn() throws IOException {
        var other = root.resolve("other");
        for (var name : List.of("genv", "gnuenv", "uu-env", "uenv", "uu-coreutils")) executable(other.resolve(name), ELF);
        var gnubin = Files.createSymbolicLink(Files.createDirectories(root.resolve("gnubin")).resolve("env"),
                other.resolve("genv"));
        var uubin = Files.createSymbolicLink(Files.createDirectories(root.resolve("uubin")).resolve("env"),
                other.resolve("uu-coreutils"));
        var script = root.resolve("srv/server");
        var start = new Start(script.toString(), List.of(), Map.of("PATH", root.toString()), false);
        var expected = new LinkedHashMap<String, List<Path>>();
        for (var env : List.of(Path.of("/usr/bin/env"), other.resolve("genv"), other.resolve("gnuenv"), gnubin)) {
            expected.put(env + " -S python3 -S", List.of());
        }
        for (var env : List.of(other.resolve("uu-env"), other.resolve("uenv"), uubin)) {
            expected.put(env + " -S python3 -S", List.of(script));
            expected.put(env + " -S python3 -S${X}", List.of(script));
            expected.put(env + " -S python3 -u", List.of());
        }

        var unread = new LinkedHashMap<String, List<Path>>();
        for (var line : expected.keySet()) {
            executable(script, "#!" + line + "\n");
            unread.put(line, LoosenedServerPrograms.unreadScripts(start, host()));
        }
        assertEquals(expected, unread);
    }

    /**
     * JF-859: a script that names itself as its interpreter, and a {@code python3} on the server's {@code PATH} whose own
     * line has uv run it, lead back to themselves: each is followed only as deep as any interpreter is.
     */
    @Test
    void aLineThatLeadsBackToItsOwnScriptIsFollowedOnlySoDeep() throws IOException {
        var env = executable(root.resolve("sys/bin/env"), ELF);
        executable(root.resolve("tools/uv"), ELF);
        var itself = executable(root.resolve("srv/itself"), "#!" + root.resolve("srv/itself") + "\n");
        var python = executable(root.resolve("tools/python3"), "#!" + env + " -S uv run --python "
                + root.resolve("tools/python3") + " --script\n");
        var path = Map.of("PATH", root.resolve("tools").toString());

        var locked = assertTimeoutPreemptively(Duration.ofSeconds(20), () -> List.of(
                lockedHere(lock(itself.toString(), List.of(), path)),
                lockedIn(lock(python.toString(), List.of(), path), python.getParent())));

        assertEquals(List.of(List.of(present(itself)), List.of(present(python), present(root.resolve("tools/uv")),
                missingFile(root.resolve("tools/python")))), locked);
    }

    /**
     * JF-1483: a server whose own command is env has what env starts locked as the same words are where they are the
     * command: the program with its name in each {@code PATH} folder ahead, the interpreter and the module a script's
     * {@code #!} line names, npm's and uv's caches, settings and project files where env's assignments put them, and the
     * Python a uv run names. It is so behind assignments, a {@code -S} string, a second env and env under another name.
     */
    @Test
    void whatAServersOwnEnvStartsIsLockedAsTheSameWordsAreAsTheCommand() throws IOException {
        var env = executable(root.resolve("sys/bin/env"), ELF).toString();
        var genv = executable(root.resolve("sys/bin/genv"), ELF).toString();
        for (var name : List.of("node", "npx", "uv", "uvx")) executable(root.resolve("tools").resolve(name), ELF);
        var ahead = Files.createDirectories(root.resolve("ahead"));
        var server = Files.writeString(Files.createDirectories(root.resolve("srv")).resolve("server.js"), "").toString();
        var script = executable(root.resolve("srv/run"), "#!" + env + " -S node --require " + server + "\n").toString();
        var python = executable(root.resolve("py/bin/python3"), ELF).toString();
        var cache = root.resolve("own-cache").toString();
        var path = Map.of("PATH", ahead + ":" + root.resolve("tools"));
        var npmCache = Map.of("PATH", path.get("PATH"), "npm_config_cache", cache);
        var uvCache = Map.of("PATH", path.get("PATH"), "UV_CACHE_DIR", cache);
        var cases = new LinkedHashMap<List<String>, ProgramLock>();
        var node = commandLock(host(), path, "node", server);
        cases.put(List.of(env, "node", server), node);
        cases.put(List.of(env, "FOO=1", "node", server), node);
        cases.put(List.of(env, "-S", "LANG=C node " + server), node);
        cases.put(List.of(env, env, "node", server), node);
        cases.put(List.of(genv, "node", server), node);
        cases.put(List.of(env, "LANG=C", script), commandLock(host(), path, script));
        cases.put(List.of(env, "npx", "-y", "pkg"), commandLock(host(), path, "npx", "-y", "pkg"));
        cases.put(List.of(env, "npm_config_cache=" + cache, "npx", "-y", "pkg"),
                commandLock(host(), npmCache, "npx", "-y", "pkg"));
        cases.put(List.of(env, "uvx", "--python", python, "tool"),
                commandLock(host(), path, "uvx", "--python", python, "tool"));
        cases.put(List.of(env, "UV_CACHE_DIR=" + cache, "uv", "run", "--python", python, server),
                commandLock(host(), uvCache, "uv", "run", "--python", python, server));

        var expected = new LinkedHashMap<List<String>, Set<LockedPath>>();
        var locked = new LinkedHashMap<List<String>, Set<LockedPath>>();
        var caches = new LinkedHashMap<List<String>, Boolean>();
        cases.forEach((words, command) -> {
            var paths = new HashSet<>(command.locked());
            paths.add(present(root.resolve("sys")));
            expected.put(words, paths);
            var lock = commandLock(host(), path, words.toArray(String[]::new));
            locked.put(words, Set.copyOf(lock.locked()));
            caches.put(words, lock.ownCaches());
        });
        assertEquals(expected, locked);
        assertEquals(cases.entrySet().stream()
                        .collect(Collectors.toUnmodifiableMap(Map.Entry::getKey, e -> e.getValue().ownCaches())),
                caches, "the Main Agent's npx and uvx keep caches of their own beside one");
        assertEquals(List.of(missingFile(ahead.resolve("node")), present(root.resolve("tools/node")),
                present(Path.of(server))), lockedHere(node), "a control: the program, its name ahead and its script");
    }

    /**
     * JF-1483: what a server's own env starts is looked up where env looks and nowhere else: on a {@code PATH=} it is
     * given, in {@code -P}'s folders, on execvp's default past {@code -i} or {@code -u PATH}, from the folder {@code -C}
     * names, and for an env under env on what the first leaves it. What that program starts in its turn is looked up on
     * the {@code PATH} it inherits, which {@code -P} leaves as it is.
     */
    @Test
    void whatAServersOwnEnvStartsIsLockedWhereEnvLooksForIt() throws IOException {
        var env = executable(root.resolve("sys/bin/env"), ELF).toString();
        var ahead = Files.createDirectories(root.resolve("ahead"));
        var node = executable(root.resolve("tools/node"), ELF);
        var own = root.resolve("own");
        var ownNode = executable(own.resolve("node"), ELF);
        var starter = executable(own.resolve("starter"), "#!" + env + " node\n");
        var app = root.resolve("app");
        var tool = executable(app.resolve("sub/tool"), ELF);
        var near = Files.writeString(app.resolve("near.js"), "");
        var path = Map.of("PATH", ahead + ":" + node.getParent());
        var onServersPath = List.of(missingFile(ahead.resolve("node")), present(node));
        var cases = new LinkedHashMap<List<String>, List<LockedPath>>();
        cases.put(List.of("PATH=" + own, "node"), List.of(present(ownNode)));
        cases.put(List.of("-P", own.toString(), "node"), List.of(present(ownNode)));
        cases.put(List.of("-i", "node"), List.of());
        cases.put(List.of("-u", "PATH", "node"), List.of());
        cases.put(List.of("-u", "HOME", "node"), onServersPath);
        cases.put(List.of("-C", app.toString(), "sub/tool"), List.of(present(tool)));
        cases.put(List.of("-C", "app", "node", "near.js"), concat(onServersPath, List.of(present(near))));
        cases.put(List.of("-P", own.toString(), "starter"), concat(List.of(present(starter)), onServersPath));
        cases.put(List.of("PATH=" + own, "starter"), List.of(present(starter), present(ownNode)));
        cases.put(List.of("PATH=" + own, env, "node"), List.of(present(ownNode)));
        cases.put(List.of("-P", own.toString(), env, "node"), onServersPath);
        // No env expands a $ outside a -S string, nor one single-quoted or escaped there: it names a folder $PATH.
        var literally = List.of(missingFile(root.resolve("$PATH/node")), present(ownNode));
        var literallyBraced = List.of(missingFile(root.resolve("${PATH}/node")), present(ownNode));
        cases.put(List.of("PATH=$PATH:" + own, "node"), literally);
        cases.put(List.of("PATH=${PATH}:" + own, "node"), literallyBraced);
        cases.put(List.of("-S", "PATH='$PATH:" + own + "' node"), literally);
        cases.put(List.of("-S", "PATH=\\$PATH:" + own + " node"), literally);
        cases.put(List.of("-S", "PATH=\\${PATH}:" + own + " node"), literallyBraced);
        cases.put(List.of("-P", "$PATH:" + own, "node"), literally);
        cases.put(List.of("PATH=$PATH:" + own, env, "node"), literally);
        cases.put(List.of("PATH=$PATH:" + own, "starter"), concat(List.of(missingFile(root.resolve("$PATH/starter")), present(starter)),
                literally));
        cases.put(List.of("-S", "PATH=${PATH}:" + own + " node"), onServersPath);

        var expected = new LinkedHashMap<List<String>, List<LockedPath>>();
        var locked = new LinkedHashMap<List<String>, List<LockedPath>>();
        cases.forEach((words, started) -> {
            expected.put(words, concat(List.of(present(root.resolve("sys"))), started));
            locked.put(words, lockedHere(lock(env, words, path)));
        });
        assertEquals(expected, locked);
    }

    /**
     * JF-1483: JClaw's own {@code PATH}, which the JDK searches for the command of a server run unfenced, is not one env
     * or a {@code #!} line searches for what it starts: those find it on the server's.
     */
    @Test
    void whatAnUnfencedServersEnvStartsIsLookedUpOnTheServersPathAlone() throws IOException {
        var env = executable(root.resolve("sys/bin/env"), ELF);
        var script = executable(root.resolve("srv/run"), "#!" + env + " tool\n");
        executable(root.resolve("server-path/bin/tool"), ELF);
        executable(root.resolve("jclaw-path/bin/tool"), ELF);
        var both = new Host(home, root.resolve("jclaw-path/bin").toString(), root);
        var path = Map.of("PATH", root.resolve("server-path/bin").toString());
        var tool = List.of(present(root.resolve("sys")), present(root.resolve("server-path")));

        assertEquals(tool, LoosenedServerPrograms.lockFor(List.of(new Start(env.toString(), List.of("tool"), path, true)),
                both).locked());
        assertEquals(concat(List.of(present(script)), tool), LoosenedServerPrograms.lockFor(List.of(new Start(
                script.toString(), List.of(), path, true)), both).locked());
    }

    /**
     * JF-1483: a server's own env whose words are not read exactly keeps the lock on what they name as they stand, as a
     * script's line does, for a server that starts from it already, though no save loosens one.
     */
    @Test
    void whatAnUnreadEnvCommandsWordsNameIsLockedAsTheyStand() throws IOException {
        var env = executable(root.resolve("sys/bin/env"), ELF).toString();
        var node = executable(root.resolve("tools/node"), ELF);
        var own = Files.createDirectories(root.resolve("own"));
        var start = new Start(env, List.of("-S", "PATH=" + own + ":${PATH} node"),
                Map.of("PATH", node.getParent().toString()), false);

        assertTrue(LoosenedServerPrograms.startsACommandLine(start, host()), "a save that would loosen it is refused");
        assertEquals(List.of(present(root.resolve("sys")), missingFile(own.resolve("node")), present(node)),
                lockedHere(LoosenedServerPrograms.lockFor(List.of(start), host())));

        var ownNode = executable(own.resolve("node"), ELF);
        for (var words : List.of(List.of("-S", "A=${HOME}", "PATH=$PATH:" + own, "node"),
                List.of("-S", "A=${HOME} PATH=\\$PATH:" + own + " node"))) {
            assertEquals(List.of(present(root.resolve("sys")), missingFile(root.resolve("$PATH/node")), present(ownNode)),
                    lockedHere(lock(env, words, start.env())), words + ": a $PATH beside a variable is still a name");
        }

        var tool = executable(root.resolve("${X}/sub/tool"), ELF);
        assertEquals(List.of(present(root.resolve("sys")), present(tool)),
                lockedHere(lock(env, List.of("-S", "-C ${X} sub/tool"), start.env())), "a folder as it is written");
        assertTrue(lock(env, List.of("-S", "npm_config_cache=${X}/cache npx"), start.env()).covers(root.resolve("${X}/cache/_npx")),
                "a setting as it is written");
    }

    /**
     * JF-1483: a script's line whose env runs env again is refused at a save, and what the second env runs is locked for
     * a server that starts from it already: on the {@code PATH} the line leaves it or its own words set.
     */
    @Test
    void whatASecondEnvOnAShebangLineRunsIsLocked() throws IOException {
        var env = executable(root.resolve("sys/bin/env"), ELF);
        var link = Files.createSymbolicLink(Files.createDirectories(root.resolve("links")).resolve("runner"), env);
        var ahead = Files.createDirectories(root.resolve("ahead"));
        var run = executable(root.resolve("tools/run"), ELF);
        var own = executable(root.resolve("own/run"), ELF);
        var script = root.resolve("srv/server");
        var start = new Start(script.toString(), List.of(), Map.of("PATH", ahead + ":" + run.getParent()), false);
        var behind = List.of(missingFile(ahead.resolve("run")), present(run));
        var linked = List.of(new LockedPath(link, Shape.LINK));
        var cases = new LinkedHashMap<String, List<LockedPath>>();
        cases.put(env + " run", behind);
        cases.put(env + " -S run -u", behind);
        cases.put(env + " " + env + " run", behind);
        cases.put(env + " PATH=" + own.getParent() + " run", List.of(present(own)));
        cases.put("PATH=" + own.getParent() + " " + env + " run", List.of(present(own)));
        cases.put(link + " run", concat(linked, behind));

        var expected = new LinkedHashMap<String, List<LockedPath>>();
        var locked = new LinkedHashMap<String, List<LockedPath>>();
        var unread = new LinkedHashMap<String, List<Path>>();
        for (var line : cases.entrySet()) {
            executable(script, "#!" + env + " -S " + line.getKey() + "\n");
            expected.put(line.getKey(), concat(List.of(present(script), present(root.resolve("sys"))), line.getValue()));
            locked.put(line.getKey(), lockedHere(LoosenedServerPrograms.lockFor(List.of(start), host())));
            unread.put(line.getKey(), LoosenedServerPrograms.unreadScripts(start, host()));
        }
        assertEquals(expected, locked);
        assertEquals(cases.keySet().stream().collect(Collectors.toUnmodifiableMap(line -> line, _ -> List.of(script))), unread);

        var inner = executable(root.resolve("tools/inner"), "#!" + env + " -S " + link + " run\n");
        executable(script, "#!" + env + " inner\n");
        assertEquals(List.of(inner), LoosenedServerPrograms.unreadScripts(start, host()), "the script whose line it is");
    }

    /**
     * JF-1483: the kernel hands an interpreter its script by the name the script was started with, so one started by a
     * relative path is read from the folder the line's {@code -C}, or uv's {@code --directory}, names (measured on macOS
     * 27.3 and in the dev image on Linux): the file there is locked. The name is a path as given, or a relative
     * {@code PATH} folder's with the command's name after it. A script started by its full path is that one file.
     */
    @Test
    void aScriptStartedByARelativePathIsLockedInTheFolderItsInterpreterReadsItFrom() throws IOException {
        var env = executable(root.resolve("sys/bin/env"), ELF);
        var py = executable(root.resolve("py/python3"), ELF);
        executable(root.resolve("py/uv"), ELF);
        var app = root.resolve("app");
        for (var at : List.of("serve", "inner", "outer", "scripts/serve", "srv/serve")) executable(app.resolve(at), ELF);
        var line = "#!" + env + " -S -C " + app + " python3\n";
        for (var at : List.of("serve", "inner", "scripts/serve", "srv/serve")) executable(root.resolve(at), line);
        executable(root.resolve("outer"), "#!./inner\n");
        executable(root.resolve("uvserve"), "#!" + env + " -S uv run --directory " + app + " --python " + py + " --script\n");
        executable(app.resolve("uvserve"), ELF);
        var path = Map.of("PATH", py.getParent().toString());
        var cases = new LinkedHashMap<Start, List<Path>>();
        cases.put(new Start("./serve", List.of(), path, false), List.of(app.resolve("serve")));
        cases.put(new Start("scripts/serve", List.of(), path, false), List.of(app.resolve("scripts/serve")));
        cases.put(new Start("serve", List.of(), Map.of("PATH", "scripts:" + py.getParent()), false),
                List.of(app.resolve("scripts/serve")));
        cases.put(new Start("serve", List.of(), Map.of("PATH", ":" + py.getParent()), false), List.of(app.resolve("serve")));
        cases.put(new Start("./outer", List.of(), path, false), List.of(app.resolve("inner"), app.resolve("outer")));
        cases.put(new Start(env.toString(), List.of("-C", "srv", "./serve"), path, false), List.of(app.resolve("serve")));
        cases.put(new Start("./uvserve", List.of(), path, false), List.of(app.resolve("uvserve")));
        cases.put(new Start(root.resolve("serve").toString(), List.of(), path, false), List.of());

        var expected = new LinkedHashMap<Start, Set<LockedPath>>();
        var locked = new LinkedHashMap<Start, Set<LockedPath>>();
        cases.forEach((start, read) -> {
            expected.put(start, read.stream().map(LoosenedServerProgramsTest::present).collect(Collectors.toUnmodifiableSet()));
            locked.put(start, LoosenedServerPrograms.lockFor(List.of(start), host()).locked().stream()
                    .filter(l -> l.path().startsWith(app) && l.shape() == Shape.PRESENT).collect(Collectors.toUnmodifiableSet()));
        });
        assertEquals(expected, locked);
    }

    /**
     * JF-1483: uv's runner is known by the file a link leads to in the lock as in the save's refusal: under a link of
     * another name its caches, settings and project files are locked as uv's own, on a {@code #!} line and as the server's
     * command, and a link named {@code uvx} to uv is uv, whose {@code .python-version} counts.
     */
    @Test
    void uvUnderAnotherNameHasItsFilesLockedAsUvs() throws IOException {
        var env = executable(root.resolve("sys/bin/env"), ELF);
        var python = executable(root.resolve("py/bin/python3"), ELF).toString();
        var links = Files.createDirectories(root.resolve("links"));
        var path = Map.of("PATH", root.resolve("elsewhere").toString());
        var script = root.resolve("srv/server");
        var words = Map.of("uv", new String[] {"run", "--python", python}, "uvx", new String[] {"--python", python, "tool"});
        var expected = new LinkedHashMap<String, Set<LockedPath>>();
        var locked = new LinkedHashMap<String, Set<LockedPath>>();
        for (var named : Map.of("myuv", "uv", "uvx", "uv", "myuvx", "uvx").entrySet()) {
            var real = executable(root.resolve("tools").resolve(named.getValue()), ELF);
            var link = Files.createSymbolicLink(links.resolve(named.getKey()), real);
            var args = words.get(named.getValue());
            var asUv = new HashSet<>(commandLock(host(), path, Stream.concat(Stream.of(real.toString()), Arrays.stream(args))
                    .toArray(String[]::new)).locked());
            asUv.add(new LockedPath(link, Shape.LINK));
            expected.put(named.getKey(), Set.copyOf(asUv));
            locked.put(named.getKey(), Set.copyOf(commandLock(host(), path, Stream.concat(Stream.of(link.toString()),
                    Arrays.stream(args)).toArray(String[]::new)).locked()));

            asUv.addAll(List.of(present(script), present(root.resolve("sys"))));
            expected.put(named.getKey() + " on a line", asUv);
            executable(script, "#!" + env + " -S " + link + " " + String.join(" ", args) + "\n");
            locked.put(named.getKey() + " on a line", Set.copyOf(lock(script.toString(), List.of(), path).locked()));
        }
        assertEquals(expected, locked);
    }

    /**
     * JF-1483: npm's runner is known by the file a link leads to too: under a link of another name npm's cache, settings
     * and project files are locked as npm's own. npm 12.2.1's npx-cli.js ran as npx through a link named npm, and its
     * npm-cli.js as npm through one named npx, so each link's lock is that file's.
     */
    @Test
    void npmUnderAnotherNameHasItsFilesLockedAsNpms() throws IOException {
        var expected = new LinkedHashMap<String, Set<LockedPath>>();
        var locked = new LinkedHashMap<String, Set<LockedPath>>();
        var readAs = new LinkedHashMap<String, String>();
        for (var link : npmLinks().entrySet()) {
            var usual = link.getValue();
            expected.put(link.getKey().toString(), swapped(npmLock(usual.toString()), usual, link.getKey()));
            locked.put(link.getKey().toString(), Set.copyOf(npmLock(link.getKey().toString()).locked()));
            readAs.put(link.getKey().getFileName().toString(), readAs(link.getKey()));
        }
        assertEquals(expected, locked);
        assertEquals(Map.of("mynpx", "npx", "npm", "npx", "mynpm", "npm", "npx", "npm"), readAs);

        var shim = executable(root.resolve("shims/mise"), ELF);
        readAs.clear();
        for (var name : List.of("npx", "npm", "node")) {
            readAs.put(name, readAs(Files.createSymbolicLink(shim.resolveSibling(name), shim)));
        }
        assertEquals(Map.of("npx", "npx", "npm", "npm", "node", "neither"), readAs, "a shim goes by its link's name");
    }

    /** JF-1483: and so where a script's {@code #!} line runs npm's runner through such a link. */
    @Test
    void npmUnderAnotherNameOnAShebangLineHasItsFilesLockedAsNpms() throws IOException {
        var env = executable(root.resolve("sys/bin/env"), ELF);
        var script = root.resolve("srv/server");
        var expected = new LinkedHashMap<String, Set<LockedPath>>();
        var locked = new LinkedHashMap<String, Set<LockedPath>>();
        for (var link : npmLinks().entrySet()) {
            var usual = link.getValue();
            executable(script, "#!" + env + " -S " + usual + " " + String.join(" ", npmWords()) + "\n");
            expected.put(link.getKey().toString(), swapped(npmLock(script.toString()), usual, link.getKey()));
            executable(script, "#!" + env + " -S " + link.getKey() + " " + String.join(" ", npmWords()) + "\n");
            locked.put(link.getKey().toString(), Set.copyOf(npmLock(script.toString()).locked()));
        }
        assertEquals(expected, locked);
    }

    /** Words npm and npx read differently: npx's package is exec, and the prefix after it that package's own option. */
    private List<String> npmWords() {
        return List.of("exec", "tsx", "--prefix", root.resolve("prefix").toString());
    }

    /** Which of npm's programs the lock took {@code command} for, given {@link #npmWords}. */
    private String readAs(Path command) {
        var lock = npmLock(command.toString());
        if (!lock.covers(home.resolve(".npm/_npx/0123"))) return "neither";
        return lock.covers(root.resolve("prefix/bin/tsx")) ? "npm" : "npx";
    }

    /** Links of other names to npm's two files, each with the link of the usual name to the same file. */
    private Map<Path, Path> npmLinks() throws IOException {
        // A --prefix that is not there is locked whole, whichever package the words name.
        Files.createDirectories(root.resolve("prefix/bin"));
        var links = new LinkedHashMap<Path, Path>();
        for (var named : Map.of("mynpx", "npx", "npm", "npx", "mynpm", "npm", "npx", "npm").entrySet()) {
            var file = executable(root.resolve("lib/npm/bin").resolve(named.getValue() + "-cli.js"), "#!/usr/bin/env node\n");
            var usual = Files.createDirectories(root.resolve("usual")).resolve(named.getValue());
            if (!Files.exists(usual)) Files.createSymbolicLink(usual, file);
            links.put(Files.createSymbolicLink(Files.createDirectories(root.resolve("links")).resolve(named.getKey()), file), usual);
        }
        return links;
    }

    private ProgramLock npmLock(String command) {
        var path = Map.of("PATH", root.resolve("elsewhere").toString());
        return commandLock(host(), path, Stream.concat(Stream.of(command), npmWords().stream()).toArray(String[]::new));
    }

    /** {@code lock}'s paths with the link {@code usual} given as {@code link}. */
    private static Set<LockedPath> swapped(ProgramLock lock, Path usual, Path link) {
        var paths = new HashSet<>(lock.locked());
        assertTrue(paths.remove(new LockedPath(usual, Shape.LINK)), usual + " is locked");
        paths.add(new LockedPath(link, Shape.LINK));
        return Set.copyOf(paths);
    }

    /** The interpreter a {@code #!} line names, then for env the program it runs: empty where there is no such line. */
    private static List<String> interpreter(String head, boolean mac) {
        var shebang = shebang(head, mac);
        if (shebang == null) return List.of();
        return shebang.env() == null ? List.of(shebang.interpreter())
                : Stream.concat(Stream.of(shebang.interpreter()), shebang.words().stream().limit(1)).toList();
    }

    /** What an env line runs: env's name, the program, the PATH and the folder the line has it found from, read exactly or not. */
    private record EnvLine(String env, @Nullable String program, @Nullable String path, @Nullable String folder,
            boolean exact) {}

    private static EnvLine envLine(String head, boolean mac) {
        var shebang = Objects.requireNonNull(shebang(head, mac));
        var env = Objects.requireNonNull(shebang.env());
        return new EnvLine(shebang.interpreter(), shebang.words().isEmpty() ? null : shebang.words().getFirst(), env.path(),
                env.folder(), shebang.exact());
    }

    private static @Nullable Shebang shebang(String head, boolean mac) {
        return LoosenedServerPrograms.shebang(head.getBytes(StandardCharsets.UTF_8), mac, Map.of(),
                name -> name.endsWith("env") ? name : null);
    }

    /**
     * Each link on the way from a server's program to its file is locked where a command could point it elsewhere: one
     * a link in a folder no command could write leads to, and one a link at the program's own name leads to. A link in
     * such a folder is followed though nothing could change it there.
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
                    lock(entry.toString(), List.of(), Map.of(), othersHost()).locked());
            assertEquals(List.of(new LockedPath(current, Shape.LINK), present(release)),
                    lock(app.resolve("server").toString(), List.of(), Map.of(), othersHost()).locked());
        } finally {
            Files.setPosixFilePermissions(readOnly, PosixFilePermissions.fromString("rwxr-xr-x"));
        }
    }

    /**
     * Linux starts a program through a chain of 40 links and refuses one of 41, where macOS stops at 32: each of the 40
     * is locked with the program, and in a chain of 41 the lock stops at the fortieth, as the kernel does.
     */
    @Test
    @EnabledOnOs(OS.LINUX)
    void eachOfTheFortyLinksLinuxStartsAProgramThroughIsLocked() throws Exception {
        assertEachLinkOfTheLongestChainIsLocked(40);

        var tooLong = chain(root.resolve("longer"), root.resolve("real/server"), 41);
        assertEquals(links(tooLong.subList(0, 40)), lockedHere(lock(tooLong.getFirst().toString(), List.of(), Map.of())));
    }

    @Test
    @EnabledOnOs(OS.MAC)
    void eachOfTheThirtyTwoLinksMacOsStartsAProgramThroughIsLocked() throws Exception {
        assertEachLinkOfTheLongestChainIsLocked(32);
    }

    /** The kernel this runs on starts a program through {@code longest} links and no more, and each is locked with it. */
    private void assertEachLinkOfTheLongestChainIsLocked(int longest) throws Exception {
        var real = executable(root.resolve("real/server"), "#!/bin/sh\necho serving\n");
        var chain = chain(root.resolve("chain"), real, longest + 1);
        var first = chain.get(1);

        // At exactly its limit Linux at times answers ELOOP while another process changes mounts, as a starting bwrap does.
        AwaitFixture.await().ignoreExceptionsInstanceOf(IOException.class).untilAsserted(() -> {
            var server = new ProcessBuilder(first.toString()).start();
            assertEquals("serving\n", new String(server.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
            assertEquals(0, server.waitFor());
        });
        var oneMore = new ProcessBuilder(chain.getFirst().toString());
        var refused = assertThrows(IOException.class, oneMore::start);
        assertTrue(refused.getMessage().contains("Too many levels of symbolic links"), refused.getMessage());

        assertEquals(concat(links(chain.subList(1, chain.size())), List.of(present(real))),
                lockedHere(lock(first.toString(), List.of(), Map.of())));
    }

    /** {@code length} links in {@code folder}, each leading to the next and the last to {@code target}, in that order. */
    private static List<Path> chain(Path folder, Path target, int length) throws IOException {
        Files.createDirectories(folder);
        var chain = new ArrayList<Path>();
        var next = target;
        for (int i = length; i >= 1; i--) {
            next = Files.createSymbolicLink(folder.resolve("link" + i), next);
            chain.addFirst(next);
        }
        return chain;
    }

    private static List<LockedPath> links(List<Path> paths) {
        return paths.stream().map(p -> new LockedPath(p, Shape.LINK)).toList();
    }

    /**
     * A link no command can replace in place still moves with its folder: where a command could rename that folder and
     * make another in its place holding a link of its own, that folder is pinned, as is each above it a command could
     * rename.
     */
    @Test
    void aLinkNoCommandCanReplaceHasEachFolderAboveItACommandCouldRenamePinned() throws IOException {
        var release = executable(root.resolve("releases/v1/server"), ELF);
        var holder = Files.createDirectories(root.resolve("w/ro"));
        var app = Files.createSymbolicLink(holder.resolve("app"), Path.of("../../releases/v1"));
        Files.setPosixFilePermissions(holder, PosixFilePermissions.fromString("r-xr-xr-x"));
        try {
            assumeFalse(Files.isWritable(holder), "a process that writes any folder, as root does, changes every link");
            var lock = lock(app.resolve("server").toString(), List.of(), Map.of(), othersHost());

            assertEquals(List.of(present(release)), lock.locked());
            assertEquals(List.of(root, root.resolve("releases"), root.resolve("w"), root.resolve("releases/v1"), holder),
                    pinnedHere(lock));
            assertEquals(List.of(), lock.sealed(), "no chmod of a command's makes another user's folder writable");
        } finally {
            Files.setPosixFilePermissions(holder, PosixFilePermissions.fromString("rwxr-xr-x"));
        }
    }

    // ===== a folder the user owns at mode 0555, which a command could make writable (JF-829) =====

    /** Runs {@code check} with {@code folders} at mode 0555, unless this process writes any folder, as root does. */
    private static void whileUnwritable(List<Path> folders, Executable check) throws Throwable {
        for (var folder : folders) Files.setPosixFilePermissions(folder, PosixFilePermissions.fromString("r-xr-xr-x"));
        try {
            assumeFalse(Files.isWritable(folders.getFirst()), "a process that writes any folder, as root does, is held by no mode");
            check.execute();
        } finally {
            for (var folder : folders) Files.setPosixFilePermissions(folder, PosixFilePermissions.fromString("rwxr-xr-x"));
        }
    }

    /**
     * A link in a folder of the user's own is locked whatever the folder's mode, and where the mode denies writing the
     * folder is sealed too, with the folders in it, not its files or links, left to write in.
     */
    @Test
    void aLinkInAFolderTheUserOwnsIsLockedWhateverItsMode() throws Throwable {
        var release = executable(root.resolve("releases/v1/server"), ELF);
        var links = Files.createDirectories(root.resolve("links"));
        var app = Files.createSymbolicLink(links.resolve("app"), Path.of("../releases/v1"));
        Files.createDirectories(links.resolve("b"));
        Files.createDirectories(links.resolve("a/inner"));
        Files.writeString(links.resolve("notes.txt"), "");
        var locked = List.of(new LockedPath(app, Shape.LINK), present(release));
        var pinned = List.of(root, links, root.resolve("releases"), root.resolve("releases/v1"));
        var command = app.resolve("server").toString();

        var writable = lock(command, List.of(), Map.of());
        assertEquals(locked, writable.locked());
        assertEquals(pinned, pinnedHere(writable));
        assertEquals(List.of(), writable.sealed(), "a folder a command writes anyway stays its to write");

        whileUnwritable(List.of(links), () -> {
            var lock = lock(command, List.of(), Map.of());
            assertEquals(locked, lock.locked());
            assertEquals(pinned, pinnedHere(lock));
            assertEquals(List.of(new SealedFolder(links, List.of(links.resolve("a"), links.resolve("b")))), lock.sealed());
        });
    }

    /**
     * A name nothing holds yet, in a folder the user owns at mode 0555: a program ahead of the server's, and a runner's
     * settings folder two levels down. Its first missing name is refused whole, and made nowhere on Linux, where the
     * folder is sealed, so no entry is left in a folder its owner made read-only. One in another user's folder, which no
     * command could make, is left out.
     */
    @Test
    void aMissingNameInAFolderTheUserOwnsIsLockedWhateverItsMode() throws Throwable {
        var ahead = Files.createDirectories(root.resolve("ahead"));
        var settings = Files.createDirectories(root.resolve("settings"));
        executable(root.resolve("uv/bin/uvx"), ELF);
        var env = Map.of("PATH", ahead + ":" + root.resolve("uv/bin"), "XDG_CONFIG_HOME", settings.resolve("a/b").toString(),
                "XDG_CACHE_HOME", root.resolve("cache").toString(), "XDG_DATA_HOME", root.resolve("data").toString());

        var writable = lock("uvx", List.of("a-mcp"), env);
        assertEquals(List.of(missingFile(ahead.resolve("uvx")), missingFile(ahead.resolve("python3")),
                missingFile(ahead.resolve("python"))), lockedIn(writable, ahead));
        assertEquals(List.of(new LockedPath(settings.resolve("a/b/uv"), Shape.MISSING_FOLDER)), lockedUnder(writable, settings));
        assertEquals(List.of(settings, settings.resolve("a"), settings.resolve("a/b")), pinnedUnder(writable, settings));
        assertEquals(List.of(), writable.sealed());

        whileUnwritable(List.of(ahead, settings), () -> {
            var lock = lock("uvx", List.of("a-mcp"), env);
            assertEquals(List.of(absent(ahead.resolve("uvx")), absent(ahead.resolve("python3")),
                    absent(ahead.resolve("python"))), lockedIn(lock, ahead));
            assertEquals(List.of(absent(settings.resolve("a"))), lockedUnder(lock, settings));
            assertEquals(List.of(settings), pinnedUnder(lock, settings), "JClaw makes no folder in it either");
            assertEquals(List.of(new SealedFolder(ahead, List.of()), new SealedFolder(settings, List.of())), lock.sealed());

            var others = lock("uvx", List.of("a-mcp"), env, othersHost());
            assertEquals(List.of(), lockedUnder(others, ahead));
            assertEquals(List.of(), lockedUnder(others, settings));
            assertEquals(List.of(), others.sealed());
        });
    }

    /**
     * A folder the user owns at mode 0555 that holds the server's program itself is not sealed: the program's own bind
     * keeps it, and the other files beside it stay as they are.
     */
    @Test
    void aFolderHoldingOnlyTheProgramIsNotSealed() throws Throwable {
        var folder = Files.createDirectories(root.resolve("own"));
        var program = executable(folder.resolve("server"), ELF);
        whileUnwritable(List.of(folder), () -> {
            var lock = lock(program.toString(), List.of(), Map.of());
            assertEquals(List.of(present(program)), lock.locked());
            assertEquals(List.of(root, folder), pinnedHere(lock));
            assertEquals(List.of(), lock.sealed());
        });
    }

    private static List<LockedPath> lockedUnder(ProgramLock lock, Path folder) {
        return lock.locked().stream().filter(l -> l.path().startsWith(folder)).toList();
    }

    private static List<Path> pinnedUnder(ProgramLock lock, Path folder) {
        return lock.pinned().stream().filter(p -> p.startsWith(folder)).toList();
    }

    /**
     * The folder holding a server's script is pinned whatever the mode of the user's own folder it is in, which is not
     * sealed: a pin holds a folder on both hosts.
     */
    @Test
    void aFolderInAFolderTheUserOwnsIsPinnedWhateverItsMode() throws Throwable {
        var above = Files.createDirectories(root.resolve("above"));
        var script = executable(above.resolve("srv/server"), ELF);
        whileUnwritable(List.of(above), () -> {
            var lock = lock(script.toString(), List.of(), Map.of());
            assertEquals(List.of(present(script)), lock.locked());
            assertEquals(List.of(root, above, script.getParent()), pinnedHere(lock));
            assertEquals(List.of(), lock.sealed());
            assertEquals(List.of(root, above), pinnedHere(lock(script.toString(), List.of(), Map.of(), othersHost())));
        });
    }

    /** A folder whose entries the fence keeps read-only itself is not sealed for them. */
    @Test
    void aFolderHoldingNothingTheLockKeepsIsNotSealed() throws Throwable {
        var real = executable(root.resolve("real/server"), ELF);
        var links = Files.createDirectories(root.resolve("links"));
        var link = Files.createSymbolicLink(links.resolve("server"), real);
        whileUnwritable(List.of(links), () -> {
            var lock = LoosenedServerPrograms.lockFor(List.of(new Start(link.toString(), List.of(), Map.of(), false)), host(),
                    p -> !p.startsWith(links));
            assertEquals(List.of(present(real)), lock.locked());
            assertEquals(List.of(), lock.sealed());
        });
    }

    /**
     * A folder could be written by the user who owns it, whatever its mode, and by any its mode lets; never where it is
     * missing, or another user's at a mode that denies it.
     */
    @Test
    void aFolderCouldBeWrittenByItsOwnerWhateverItsMode() throws Throwable {
        var folder = Files.createDirectories(root.resolve("folder"));
        var uid = HarnessSandbox.uid();
        assertEquals(((Number) Files.getAttribute(folder, "unix:uid")).longValue(), uid);
        assertTrue(HarnessSandbox.couldWrite(folder, uid));
        assertTrue(HarnessSandbox.couldWrite(folder, uid + 1), "its mode lets this process write it");
        assertFalse(HarnessSandbox.couldWrite(root.resolve("missing"), uid));
        whileUnwritable(List.of(folder), () -> {
            assertTrue(HarnessSandbox.couldWrite(folder, uid));
            assertFalse(HarnessSandbox.couldWrite(folder, uid + 1));
        });
    }

    /**
     * Nor does a file system reported read-only settle it: on Linux Java answers for the outermost folder on the same
     * device, which is read-only where a service manager reopens only some folders of a read-only disk as writable. macOS's
     * system volume stands in for one here.
     */
    @Test
    void aFolderCouldBeWrittenByItsOwnerWhateverItsFileSystemSays() throws IOException {
        var system = Path.of("/usr/bin");
        assumeTrue(Files.getFileStore(system).isReadOnly(), "this host mounts /usr/bin writable");
        assertTrue(HarnessSandbox.couldWrite(system, ((Number) Files.getAttribute(system, "unix:uid")).longValue()));
    }

    /**
     * What the operator's save takes into a server's record must be what the operator confirmed: each path the save
     * would add or finds made in place of the one recorded, every one when there was no record, unless the save names
     * it; never one that is gone, nor any where the server keeps no record. A record holding paths alone is none.
     */
    @Test
    void aSaveTakesIntoTheRecordOnlyTheProjectFilesItConfirms() {
        var ab = "{\"/p/a\":\"1 t\",\"/p/b\":\"2 t\"}";
        assertEquals(List.of("/p/a", "/p/b"), LoosenedServerPrograms.unconfirmed(null, ab, List.of()));
        assertEquals(List.of("/p/b"), LoosenedServerPrograms.unconfirmed("{\"/p/a\":\"1 t\"}", ab, List.of()));
        assertEquals(List.of("/p/a"), LoosenedServerPrograms.unconfirmed("{\"/p/a\":\"1 s\",\"/p/b\":\"2 t\"}", ab,
                List.of()), "made again since");
        assertEquals(List.of("/p/b"), LoosenedServerPrograms.unconfirmed("{}", ab, List.of("/p/a")));
        assertEquals(List.of(), LoosenedServerPrograms.unconfirmed("{\"/p/a\":\"1 s\"}", ab, List.of("/p/a", "/p/b")));
        assertEquals(List.of(), LoosenedServerPrograms.unconfirmed(ab, "{\"/p/a\":\"1 t\"}", List.of()));
        assertEquals(List.of(), LoosenedServerPrograms.unconfirmed(null, "{}", List.of()));
        assertEquals(List.of(), LoosenedServerPrograms.unconfirmed("{\"/p/a\":\"1 t\"}", null, List.of()));
        assertEquals(List.of("/p/a", "/p/b"), LoosenedServerPrograms.unconfirmed("[\"/p/a\",\"/p/b\"]", ab, List.of()));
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

    /** JF-1483: so does one whose own env starts npx, since env hands npx the cache JClaw names in its environment. */
    @Test
    void aFencedServerWhoseOwnEnvStartsNpxGetsRunnerFilesOfItsOwn() throws IOException {
        var env = executable(root.resolve("sys/bin/env"), ELF).toString();
        executable(root.resolve("n/bin/npx"), ELF);
        var path = Map.of("PATH", root.resolve("n/bin").toString());
        var fenced = new Start(env, List.of("npx", "-y", "a-mcp"), path, false);
        var unfenced = new Start(env, List.of("npx", "-y", "b-mcp"), path, true);
        var own = root.resolve("own");

        var running = LoosenedServerPrograms.asTheyRun(List.of(new Loosened(7, fenced, Set.of("PATH")),
                new Loosened(8, unfenced, Set.of("PATH"))), host(), own);

        assertEquals(List.of(own.resolve("7/npm").toString(), unfenced), List.of(running.getFirst().env()
                .getOrDefault("npm_config_cache", "the operator's"), running.get(1)));
    }

    /** JF-1483: and so does one that starts npx through a link of another name. */
    @Test
    void aFencedServerStartedThroughALinkToNpxGetsRunnerFilesOfItsOwn() throws IOException {
        var mynpx = Files.createSymbolicLink(root.resolve("mynpx"), executable(root.resolve("npm/bin/npx-cli.js"), ELF));
        var fenced = new Start(mynpx.toString(), List.of("-y", "a-mcp"), Map.of(), false);
        var unfenced = new Start(mynpx.toString(), List.of("-y", "b-mcp"), Map.of(), true);
        var own = root.resolve("own");

        var running = LoosenedServerPrograms.asTheyRun(List.of(new Loosened(7, fenced, Set.of()),
                new Loosened(8, unfenced, Set.of())), host(), own);

        assertEquals(List.of(own.resolve("7/npm").toString(), unfenced), List.of(running.getFirst().env()
                .getOrDefault("npm_config_cache", "the operator's"), running.get(1)));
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

    // ===== JF-797: on Linux, a loosened server's own start is refused where no mount holds what it runs =====

    private @Nullable String refusal(Start start, @Nullable Map<String, String> saved) {
        return LoosenedServerPrograms.startRefusal("jf797", start, saved, host(), _ -> true);
    }

    private Map<String, String> saved(Start start) {
        return LoosenedServerPrograms.projectFilesFound(start, host(), _ -> true);
    }

    private static String linkRefusal(String links) {
        return "MCP server 'jf797' is not started: what it starts goes through a link the Main Agent's commands could"
                + " replace, and on Linux the fence cannot hold a link in place: " + links + ". Name the real path in"
                + " the server's command, arguments or environment, or on the #! line of a script it starts through,"
                + " instead, or put what the link leads to in place of the link.";
    }

    private static String madeRefusal(String files, String pronoun) {
        return "MCP server 'jf797' is not started: " + files + ("it".equals(pronoun) ? " was" : " were") + " made where"
                + " it starts after the operator last saved it, which on Linux the Main Agent's commands could have done."
                + " Check " + pronoun + ", then save the server again.";
    }

    private static final String NO_RECORD = "MCP server 'jf797' is not started: JClaw has no record of the npm and uv"
            + " project files where it starts, which it makes when the operator saves the server, and on Linux it starts"
            + " a server with a loosened fence only against that record.";

    /**
     * The link {@code uv tool install} leaves in {@code ~/.local/bin} sits in a folder a fenced command can write, and
     * no bind mount lands on a link: the start through it is refused, naming where it leads, and the server named by
     * that path starts.
     */
    @Test
    void aStartThroughALinkACommandCouldReplaceIsRefusedNamingTheRealPathUntilTheCommandNamesIt() throws IOException {
        var real = executable(home.resolve(".local/share/uv/tools/workspace-mcp/bin/workspace-mcp"), ELF);
        var link = Files.createSymbolicLink(Files.createDirectories(home.resolve(".local/bin")).resolve("workspace-mcp"),
                real);
        var env = Map.of("PATH", link.getParent().toString());
        var linked = new Start("workspace-mcp", List.of(), env, true);

        assertEquals(linkRefusal(link + " leads to " + real), refusal(linked, saved(linked)));
        var direct = new Start(real.toString(), List.of(), env, true);
        assertNull(refusal(direct, saved(direct)));
    }

    /**
     * A project file that appeared is named before a link: the save that clears the link's refusal records the project
     * files, and would otherwise take in one the operator was never shown.
     */
    @Test
    void aProjectFileThatAppearedIsNamedBeforeALinkSoNoSaveTakesItInUnseen() throws IOException {
        var real = executable(root.resolve("uv/bin/uvx"), ELF);
        var links = Files.createDirectories(root.resolve("links"));
        var link = Files.createSymbolicLink(links.resolve("uvx"), real);
        var project = Files.createDirectories(root.resolve("project"));
        var start = new Start("uvx", List.of("--directory", project.toString(), "server"),
                Map.of("PATH", links.toString()), false);
        var atSave = saved(start);
        var pyproject = Files.writeString(project.resolve("pyproject.toml"), "");

        assertEquals(madeRefusal(pyproject.toString(), "it"), refusal(start, atSave));
        assertEquals(linkRefusal(link + " leads to " + real), refusal(start, saved(start)));
    }

    /**
     * A link on a runner's own settings, as a dotfile manager leaves {@code ~/.npmrc}, is refused too, with a remedy
     * that does not depend on the link being on the program's own path.
     */
    @Test
    void aLinkOnARunnersOwnSettingsIsRefusedWithARemedyThatFitsIt() throws IOException {
        executable(root.resolve("n/bin/npx"), ELF);
        var dotfile = Files.writeString(Files.createDirectories(home.resolve("dotfiles")).resolve("npmrc"), "");
        var npmrc = Files.createSymbolicLink(home.resolve(".npmrc"), dotfile);
        var start = new Start("npx", List.of("-y", "cowsay"), Map.of("PATH", root.resolve("n/bin").toString()), false);

        assertEquals(linkRefusal(npmrc + " leads to " + dotfile), refusal(start, saved(start)));
    }

    /** A link among the folders above what the start runs, as a {@code current} folder pointing at a release is. */
    @Test
    void aFolderLinkAboveWhatAStartRunsRefusesItNamingWhereItLeads() throws IOException {
        var release = Files.createDirectories(root.resolve("srv/v2"));
        Files.writeString(release.resolve("server.js"), "");
        var current = Files.createSymbolicLink(root.resolve("srv/current"), Path.of("v2"));
        var other = Files.createSymbolicLink(root.resolve("srv/previous"), Path.of("v2"));
        executable(root.resolve("node/bin/node"), ELF);
        var env = Map.of("PATH", root.resolve("node/bin").toString());
        var start = new Start("node", List.of(current.resolve("server.js").toString(),
                other.resolve("server.js").toString()), env, false);

        assertEquals(linkRefusal(current + " leads to " + release + "; " + other + " leads to " + release),
                refusal(start, saved(start)));
    }

    /**
     * JF-859: a link only a script's {@code #!} line names, or that its line's runner reads its settings through, refuses
     * the start as the same words in the server's command do. A save does not clear it, for the project files are the only
     * thing a save records; the line naming the real path does.
     */
    @Test
    void aLinkAScriptsLineGoesThroughRefusesTheStartUntilTheLineNamesTheRealPath() throws IOException {
        var env = executable(root.resolve("sys/bin/env"), ELF);
        for (var name : List.of("node", "npx")) executable(root.resolve("tools").resolve(name), ELF);
        var release = Files.createDirectories(root.resolve("srv/v2"));
        Files.writeString(release.resolve("hook.js"), "");
        var current = Files.createSymbolicLink(root.resolve("srv/current"), Path.of("v2"));
        var dotfile = Files.writeString(Files.createDirectories(home.resolve("dotfiles")).resolve("npmrc"), "");
        var npmrc = Files.createSymbolicLink(home.resolve(".npmrc"), dotfile);
        var script = root.resolve("app/server");
        var start = new Start(script.toString(), List.of(), Map.of("PATH", root.resolve("tools").toString()), true);

        executable(script, "#!" + env + " -S node --require " + current.resolve("hook.js") + "\n");
        assertEquals(linkRefusal(current + " leads to " + release), refusal(start, saved(start)));
        executable(script, "#!" + env + " -S node --require " + release.resolve("hook.js") + "\n");
        assertNull(refusal(start, saved(start)));

        executable(script, "#!" + env + " -S npx -y tsx\n");
        assertEquals(linkRefusal(npmrc + " leads to " + dotfile), refusal(start, saved(start)));
        executable(script, "#!" + env + " -S npm_config_userconfig=" + dotfile + " npx -y tsx\n");
        assertNull(refusal(start, saved(start)));
    }

    /**
     * The last of the 40 links Linux starts a program through, and the only one in a folder a command could write, the
     * others another user's: a command could point it at a program of its own, so the start is refused, naming it.
     */
    @Test
    @EnabledOnOs(OS.LINUX)
    void aStartWhoseFortiethLinkACommandCouldReplaceIsRefusedNamingThatLink() throws IOException {
        var real = executable(root.resolve("real/server"), ELF);
        var last = chain(root.resolve("rw"), real, 1).getFirst();
        var readOnly = root.resolve("ro");
        var first = chain(readOnly, last, 39).getFirst();
        Files.setPosixFilePermissions(readOnly, PosixFilePermissions.fromString("r-xr-xr-x"));
        try {
            assumeFalse(Files.isWritable(readOnly), "a process that writes any folder, as root does, replaces every link");
            var start = new Start(first.toString(), List.of(), Map.of(), true);

            assertEquals(linkRefusal(last + " leads to " + real),
                    LoosenedServerPrograms.startRefusal("jf797", start, saved(start), othersHost(), _ -> true));
        } finally {
            Files.setPosixFilePermissions(readOnly, PosixFilePermissions.fromString("rwxr-xr-x"));
        }
    }

    /**
     * A link no fenced command could replace refuses nothing: one in a folder it could not write, and one the fence keeps
     * read-only itself. The same link in a folder it can write does, and so does one in a folder of the user's own at
     * mode 0555, since a command could have pointed the link elsewhere and then made the folder read-only (JF-829).
     */
    @Test
    void aLinkNoFencedCommandCanReplaceRefusesNothing() throws IOException {
        var real = executable(root.resolve("real/bin/server"), ELF);
        var readOnly = Files.createDirectories(root.resolve("ro"));
        var fixed = Files.createSymbolicLink(readOnly.resolve("server"), real);
        Files.setPosixFilePermissions(readOnly, PosixFilePermissions.fromString("r-xr-xr-x"));
        try {
            assumeFalse(Files.isWritable(readOnly), "a process that writes any folder, as root does, replaces every link");
            var start = new Start(fixed.toString(), List.of(), Map.of(), true);
            assertNull(LoosenedServerPrograms.startRefusal("jf797", start, saved(start), othersHost(), _ -> true),
                    "in a folder no command could write");
            assertEquals(linkRefusal(fixed + " leads to " + real), refusal(start, saved(start)), "in the user's own");
        } finally {
            Files.setPosixFilePermissions(readOnly, PosixFilePermissions.fromString("rwxr-xr-x"));
        }
        var jclaw = Files.createDirectories(root.resolve("jclaw"));
        var start = new Start(Files.createSymbolicLink(jclaw.resolve("server"), real).toString(), List.of(), Map.of(), true);
        assertEquals(linkRefusal(jclaw.resolve("server") + " leads to " + real), refusal(start, saved(start)));
        assertNull(LoosenedServerPrograms.startRefusal("jf797", start, saved(start), host(), p -> !p.startsWith(jclaw)),
                "in a folder the fence keeps read-only");
    }

    /**
     * No mount keeps a missing npm or uv project file from being made: a file that has appeared where the server starts
     * since the operator's save refuses the start, naming it, until a save records it; one removed since refuses nothing.
     */
    @Test
    void aProjectFileThatAppearedSinceTheSaveRefusesTheStartUntilASaveRecordsIt() throws IOException {
        executable(root.resolve("uv/bin/uvx"), ELF);
        var project = Files.createDirectories(root.resolve("project"));
        var lockFile = Files.writeString(project.resolve("uv.lock"), "");
        var start = new Start("uvx", List.of("--directory", project.toString(), "server"),
                Map.of("PATH", root.resolve("uv/bin").toString()), false);
        var atSave = saved(start);
        assertEquals(List.of(lockFile.toString()), atSave.keySet().stream().filter(p -> p.startsWith(root.toString())).toList());
        assertNull(refusal(start, atSave), "unchanged since the save");

        var pyproject = Files.writeString(project.resolve("pyproject.toml"), "");
        assertEquals(madeRefusal(pyproject.toString(), "it"), refusal(start, atSave));
        var venv = Files.createDirectories(root.resolve(".venv"));
        assertEquals(madeRefusal(venv + " and " + pyproject, "them"), refusal(start, atSave));

        var again = saved(start);
        assertNull(refusal(start, again), "saved again");
        Files.delete(lockFile);
        assertNull(refusal(start, again), "one removed since was not made by a command");
    }

    /**
     * A recorded project file or folder deleted and made again since the save is not the one the save recorded, so the
     * start is refused naming it until a save records it again, while one written to, or a folder given a new entry,
     * is still the one recorded.
     */
    @Test
    void aRecordedProjectFileMadeAgainRefusesTheStartWhileOneWrittenToDoesNot() throws IOException {
        executable(root.resolve("uv/bin/uvx"), ELF);
        var project = Files.createDirectories(root.resolve("project"));
        var pyproject = Files.writeString(project.resolve("pyproject.toml"), "[project]\n");
        var venv = Files.createDirectories(project.resolve(".venv"));
        var start = new Start("uvx", List.of("--directory", project.toString(), "server"),
                Map.of("PATH", root.resolve("uv/bin").toString()), false);
        var atSave = saved(start);

        Files.writeString(pyproject, "name = 'p'\n", StandardOpenOption.APPEND);
        Files.writeString(venv.resolve("pyvenv.cfg"), "");
        assertNull(refusal(start, atSave), "the same file written to, and the same folder with a new entry");

        Files.delete(pyproject);
        Files.writeString(pyproject, "[project]\n");
        assertEquals(madeRefusal(pyproject.toString(), "it"), refusal(start, atSave));
        Files.delete(venv.resolve("pyvenv.cfg"));
        Files.delete(venv);
        Files.createDirectory(venv);
        assertEquals(madeRefusal(pyproject + " and " + venv, "them"), refusal(start, atSave));
        assertNull(refusal(start, saved(start)), "saved again");
    }

    /**
     * uvx reads no {@code .python-version} where it starts, unlike {@code uv run}, so one there is neither locked for
     * it nor refuses its start.
     */
    @Test
    void aPythonVersionFileLocksOnlyAUvRunServerNotAUvxOne() throws IOException {
        executable(root.resolve("uv/bin/uv"), ELF);
        executable(root.resolve("uv/bin/uvx"), ELF);
        var project = Files.createDirectories(root.resolve("project"));
        var path = Map.of("PATH", root.resolve("uv/bin").toString());
        var uvx = new Start("uvx", List.of("--directory", project.toString(), "server"), path, false);
        var uvRun = new Start("uv", List.of("--directory", project.toString(), "run", "server"), path, false);
        var uvxAtSave = saved(uvx);
        var uvRunAtSave = saved(uvRun);

        var pin = Files.writeString(project.resolve(".python-version"), "3.12\n");
        assertEquals(uvxProjectAbsent(project), lockedIn(LoosenedServerPrograms.lockFor(List.of(uvx), host()), project));
        assertNull(refusal(uvx, uvxAtSave));
        assertEquals(madeRefusal(pin.toString(), "it"), refusal(uvRun, uvRunAtSave));
    }

    /** npm's global program for the package, which npx runs before any download, is one such file too. */
    @Test
    void theGlobalProgramNpxWouldRunAppearingRefusesTheStart() throws IOException {
        executable(root.resolve("n/bin/npx"), ELF);
        var prefix = Files.createDirectories(root.resolve("global"));
        var start = new Start("npx", List.of("-y", "cowsay"), Map.of("PATH", root.resolve("n/bin").toString(),
                "npm_config_prefix", prefix.toString()), false);
        var atSave = saved(start);

        var planted = executable(prefix.resolve("bin/cowsay"), ELF);
        assertEquals(madeRefusal(planted.toString(), "it"), refusal(start, atSave));
    }

    /**
     * A file the fence keeps read-only could not have been made by a fenced command, so its appearing refuses nothing:
     * one in a folder the fence keeps, and one in an installation the lock holds read-only whole.
     */
    @Test
    void aProjectFileNoFencedCommandCouldMakeRefusesNothing() throws IOException {
        var node = root.resolve("node");
        executable(node.resolve("bin/npx"), ELF);
        var start = new Start("npx", List.of("-y", "cowsay"), Map.of("PATH", node.resolve("bin").toString(),
                "npm_config_prefix", node.toString()), false);
        var atSave = saved(start);

        executable(node.resolve("bin/cowsay"), ELF);
        assertNull(refusal(start, atSave), "in the node installation, which the lock binds read-only");
        Files.writeString(root.resolve("package.json"), "{}");
        assertNull(LoosenedServerPrograms.startRefusal("jf797", start, atSave, host(), p -> !p.startsWith(root)),
                "in a folder the fence keeps");
        assertEquals(madeRefusal(root.resolve("package.json").toString(), "it"), refusal(start, atSave));
    }

    /**
     * A server the operator has not saved since project files were recorded is refused until saved again, naming the
     * files there to check first, since that save records them.
     */
    @Test
    void aServerWithNoRecordIsRefusedUntilSavedAgain() throws IOException {
        executable(root.resolve("uv/bin/uvx"), ELF);
        var project = Files.createDirectories(root.resolve("project"));
        var start = new Start("uvx", List.of("--directory", project.toString(), "server"),
                Map.of("PATH", root.resolve("uv/bin").toString()), false);
        Predicate<Path> here = p -> p.startsWith(root);

        assertEquals(NO_RECORD + " Save the server again.",
                LoosenedServerPrograms.startRefusal("jf797", start, null, host(), here));
        var pyproject = Files.writeString(project.resolve("pyproject.toml"), "");
        assertEquals(NO_RECORD + " Check " + pyproject + ", then save the server again.",
                LoosenedServerPrograms.startRefusal("jf797", start, null, host(), here));
        assertNull(LoosenedServerPrograms.startRefusal("jf797", start, saved(start), host(), here), "once saved");
    }

    /**
     * JF-859: a server whose script's {@code #!} line runs npm's or uv's runner is held to the project files its save
     * recorded, as one whose command is that runner is: refused with no record, starting once saved, refused naming a file
     * made since, and starting once a save records that. A line that runs no runner needs no record.
     */
    @Test
    void aServerWhoseScriptsLineRunsARunnerIsHeldToTheProjectFilesItsSaveRecorded() throws IOException {
        var env = executable(root.resolve("sys/bin/env"), ELF);
        for (var name : List.of("node", "npx", "uv")) executable(root.resolve("tools").resolve(name), ELF);
        var python = executable(root.resolve("py/python3"), ELF);
        var script = root.resolve("app/server");
        var start = new Start(script.toString(), List.of(), Map.of("PATH", root.resolve("tools").toString()), true);
        Predicate<Path> here = p -> p.startsWith(root);
        var lines = Map.of("uv run --python " + python + " --script", "pyproject.toml", "npx -y tsx", "package.json");

        for (var line : lines.entrySet()) {
            executable(script, "#!" + env + " -S " + line.getKey() + "\n");
            assertEquals(NO_RECORD + " Save the server again.",
                    LoosenedServerPrograms.startRefusal("jf797", start, null, host(), here), line.getKey());
            var atSave = saved(start);
            assertNull(refusal(start, atSave), line.getKey() + " once saved");

            var made = Files.writeString(root.resolve(line.getValue()), "");
            assertEquals(madeRefusal(made.toString(), "it"), refusal(start, atSave), line.getKey());
            assertNull(refusal(start, saved(start)), line.getKey() + " saved again");
        }
        executable(script, "#!" + env + " -S node --flag\n");
        assertNull(LoosenedServerPrograms.startRefusal("jf797", start, null, host(), here), "a line that runs no runner");
    }

    /**
     * JF-1483: what a server's own env starts is held as the command itself is: a link to it a command could replace
     * refuses the start until env is given the real path. A link env does not look through, on a {@code PATH} its own
     * {@code PATH=} replaces or on JClaw's, refuses nothing.
     */
    @Test
    void aLinkToWhatAServersOwnEnvStartsRefusesTheStartWhereEnvLooksThroughIt() throws IOException {
        var env = executable(root.resolve("sys/bin/env"), ELF).toString();
        var real = executable(root.resolve("opt/node/bin/node"), ELF);
        var link = Files.createSymbolicLink(Files.createDirectories(root.resolve("links")).resolve("node"), real);
        var other = executable(root.resolve("other/node"), ELF);
        var linked = Map.of("PATH", link.getParent().toString());

        var through = new Start(env, List.of("FOO=1", "node", "server.js"), linked, false);
        assertEquals(linkRefusal(link + " leads to " + real), refusal(through, saved(through)));
        for (var words : List.of(List.of(real.toString(), "server.js"), List.of("PATH=" + other.getParent(), "node"))) {
            var start = new Start(env, words, linked, false);
            assertNull(refusal(start, saved(start)), words.toString());
        }
        var unfenced = new Start(env, List.of("node"), Map.of("PATH", other.getParent().toString()), true);
        assertNull(LoosenedServerPrograms.startRefusal("jf797", unfenced, saved(unfenced),
                new Host(home, link.getParent().toString(), root), _ -> true), "a link on JClaw's own PATH");
    }

    /**
     * JF-1483: a Python virtual environment's {@code python} is a link, and run by its real path it finds none of the
     * environment's packages (measured with Python 3.14.4 and 3.13.18 on Linux): the refusal names the copy to put in its
     * place, with which the server starts. A program in the environment's own {@code bin} starts as it is, since the lock
     * then holds the whole environment, unless its {@code python} goes on through a link outside, as one on uv's own
     * Python does. A link that is not on the way to that {@code python} is refused as any other.
     */
    @Test
    void aVirtualEnvironmentsLinkedPythonIsToldToBeReplacedByACopy() throws IOException {
        var env = executable(root.resolve("sys/bin/env"), ELF).toString();
        var real = executable(root.resolve("base/bin/python3"), ELF);
        var venv = Files.createDirectories(root.resolve("venv"));
        Files.writeString(venv.resolve("pyvenv.cfg"), "home = " + real.getParent() + "\n");
        var python = Files.createSymbolicLink(Files.createDirectories(venv.resolve("bin")).resolve("python"), real);
        var tool = executable(venv.resolve("bin/tool"), "#!" + python + "\n");
        var byPath = new Start(python.toString(), List.of("server.py"), Map.of(), true);
        var byEnv = new Start(env, List.of("PATH=" + python.getParent(), "python", "server.py"), Map.of(), true);
        var byTool = new Start(tool.toString(), List.of(), Map.of(), true);
        var copy = " For this Python virtual environment, put a copy of " + real + " in place of " + python + ": Python run by"
                + " its real path does not find the environment's packages.";
        var refused = linkRefusal(python + " leads to " + real) + copy;

        assertEquals(List.of(refused, refused), List.of(Objects.toString(refusal(byPath, Map.of())),
                Objects.toString(refusal(byEnv, Map.of()))));
        assertNull(refusal(byTool, Map.of()), "a program in its bin");
        var config = Files.createSymbolicLink(root.resolve("current.json"), Files.writeString(root.resolve("a.json"), ""));
        assertEquals(linkRefusal(config + " leads to " + root.resolve("a.json")), refusal(new Start(tool.toString(),
                List.of(config.toString()), Map.of(), true), Map.of()), "another link");

        var base = Files.createSymbolicLink(root.resolve("python-3"), real.getParent().getParent());
        Files.delete(python);
        Files.createSymbolicLink(python, base.resolve("bin/python3"));
        assertEquals(linkRefusal(base + " leads to " + root.resolve("base")) + copy, refusal(byTool, Map.of()));

        Files.delete(python);
        executable(python, ELF);
        assertNull(refusal(byPath, Map.of()), "a copy in the link's place");
        assertNull(refusal(byEnv, Map.of()), "a copy in the link's place, through env");
        assertNull(refusal(byTool, Map.of()), "a copy in the link's place, for a program in its bin");
    }

    /**
     * JF-1483: a server whose own env starts npm's or uv's runner is held to the project files its save recorded, as one
     * whose command is that runner is, in the folder env's {@code -C} names.
     */
    @Test
    void aServerWhoseOwnEnvStartsARunnerIsHeldToTheProjectFilesItsSaveRecorded() throws IOException {
        var env = executable(root.resolve("sys/bin/env"), ELF).toString();
        for (var name : List.of("node", "npx", "uv")) executable(root.resolve("tools").resolve(name), ELF);
        var python = executable(root.resolve("py/python3"), ELF).toString();
        var app = Files.createDirectories(root.resolve("app"));
        var path = Map.of("PATH", root.resolve("tools").toString());
        Predicate<Path> here = p -> p.startsWith(root);
        var starts = new LinkedHashMap<Start, Path>();
        starts.put(new Start(env, List.of("npx", "-y", "tsx"), path, true), root.resolve("package.json"));
        starts.put(new Start(env, List.of("-C", app.toString(), "uv", "run", "--python", python, "x.py"), path, true),
                app.resolve("pyproject.toml"));

        for (var start : starts.entrySet()) {
            var on = start.getKey().args().toString();
            assertEquals(NO_RECORD + " Save the server again.",
                    LoosenedServerPrograms.startRefusal("jf797", start.getKey(), null, host(), here), on);
            var atSave = saved(start.getKey());
            assertNull(refusal(start.getKey(), atSave), on + " once saved");

            var made = Files.writeString(start.getValue(), "");
            assertEquals(madeRefusal(made.toString(), "it"), refusal(start.getKey(), atSave), on);
            assertNull(refusal(start.getKey(), saved(start.getKey())), on + " saved again");
        }
        var node = new Start(env, List.of("node", "server.js"), path, true);
        assertNull(LoosenedServerPrograms.startRefusal("jf797", node, null, host(), here), "a program that is no runner");
    }

    /**
     * JF-1483: a server started through a link of another name to npx, in a folder no command can write, is held to that
     * record as npx is, and saving it again is all it needs.
     */
    @Test
    void aServerStartedThroughALinkToNpxIsHeldToTheProjectFilesItsSaveRecorded() throws IOException {
        var system = root.resolve("system");
        var file = executable(system.resolve("npm/bin/npx-cli.js"), ELF);
        var mynpx = Files.createSymbolicLink(system.resolve("mynpx"), file);
        Predicate<Path> writable = p -> p.startsWith(root) && !p.startsWith(system);
        var start = new Start(mynpx.toString(), List.of("-y", "tsx"), Map.of(), true);
        var project = Files.writeString(root.resolve("package.json"), "");

        assertEquals(NO_RECORD + " Check " + project + ", then save the server again.",
                LoosenedServerPrograms.startRefusal("jf797", start, null, host(), writable));
        var record = LoosenedServerPrograms.projectFilesFound(start, host(), writable);
        assertNull(LoosenedServerPrograms.startRefusal("jf797", start, record, host(), writable), "saved again");
    }

    /**
     * A server with no record whose start looks for no npm or uv project file the fence keeps starts, since none could
     * appear: one that runs a script with {@code node}, and one whose project files lie where the fence keeps them
     * read-only. A no-record {@code npx} server, which looks for them, is still refused.
     */
    @Test
    void aServerWithNoRecordWhoseStartLooksForNoProjectFileIsNotRefused() throws IOException {
        executable(root.resolve("node/bin/node"), ELF);
        executable(root.resolve("node/bin/npx"), ELF);
        var script = Files.writeString(Files.createDirectories(root.resolve("srv")).resolve("server.js"), "");
        var path = Map.of("PATH", root.resolve("node/bin").toString());
        var node = new Start("node", List.of(script.toString()), path, false);
        var npx = new Start("npx", List.of("-y", "cowsay"), path, false);

        assertEquals(Map.of(), saved(node));
        assertNull(LoosenedServerPrograms.startRefusal("jf797", node, null, host(), _ -> true));
        assertNull(LoosenedServerPrograms.startRefusal("jf797", npx, null, host(), _ -> false), "all kept read-only");
        assertEquals(NO_RECORD + " Save the server again.", refusal(npx, null));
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
                (deny file-write* file-mount (subpath "/srv/jclaw"))
                (deny file-write* file-mount (subpath "/opt/play1"))
                (deny file-write* file-mount (subpath "/home/op/.gradle"))
                (allow file-write* file-mount (subpath "/srv/jclaw/workspace"))
                (deny file-read* file-write* file-mount (subpath "/srv/jclaw/data"))
                (deny file-read* file-write* file-mount (subpath "/srv/jclaw/certs"))
                (deny file-read* file-write* file-mount (subpath "/srv/jclaw/logs"))
                (allow file-read* (subpath "/srv/jclaw/data/backups"))
                (deny file-clone (literal "/srv") (literal "/srv/jclaw"))
                (deny file-write-create file-write-unlink file-mount (literal "/home"))
                (deny file-write-create file-write-unlink file-mount (literal "/home/op"))
                (deny file-write-create file-write-unlink file-mount (literal "/opt"))
                (deny file-write-create file-write-unlink file-mount (literal "/srv"))
                (deny file-write-create file-write-unlink file-mount (literal "/srv/jclaw"))
                (deny file-write-create file-write-unlink file-mount (literal "/srv/jclaw/workspace"))
                (deny file-write* file-mount file-link (subpath "/home/op/.nvm/versions/node/v24"))
                (deny file-write* file-mount file-link (subpath "/home/op/bin/server.js"))
                (deny file-write* file-mount file-link (subpath "/home/op/.local/bin/npx"))
                (deny file-write* file-mount file-link (subpath "/home/op/.npm"))
                (deny file-write* file-mount file-link (subpath "/srv/jclaw/workspace/main/server.js"))
                (deny file-write-create file-write-unlink file-mount (literal "/home/op/.local"))
                (deny file-write-create file-write-unlink file-mount (literal "/home/op/.local/bin"))
                (deny file-write-create file-write-unlink file-mount (literal "/srv/jclaw/workspace/main"))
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
     * would hide it. Each locked path is bound read-only after the pins on its side, one in the workspaces last but for
     * the X cookies and the attach socket: a missing file as an empty one, a missing folder as an empty tmpfs, and a link
     * not at all, since a mount lands where it leads.
     */
    @Test
    void theLinuxArgvPinsFoldersBeforeTheBindsAboveThemAndLocksPathsAfterThePins() {
        assertEquals(List.of("bwrap", "--unshare-user", "--dev-bind", "/", "/",
                        "--bind", "/home/op/.local", "/home/op/.local",
                        "--bind", "/home/op/.local/bin", "/home/op/.local/bin",
                        "--ro-bind", "/home/op/.nvm/versions/node/v24", "/home/op/.nvm/versions/node/v24",
                        "--ro-bind", "/dev/null", "/home/op/.local/bin/npx",
                        "--tmpfs", "/home/op/.npm", "--remount-ro", "/home/op/.npm",
                        "--ro-bind-try", "/srv/jclaw", "/srv/jclaw",
                        "--ro-bind-try", "/opt/play1", "/opt/play1",
                        "--ro-bind-try", "/home/op/.gradle", "/home/op/.gradle",
                        "--bind", "/srv/jclaw/workspace", "/srv/jclaw/workspace",
                        "--bind", "/srv/jclaw/workspace/main", "/srv/jclaw/workspace/main",
                        "--tmpfs", "/srv/jclaw/data", "--tmpfs", "/srv/jclaw/certs", "--tmpfs", "/srv/jclaw/logs",
                        "--ro-bind", "/srv/jclaw/data/backups", "/srv/jclaw/data/backups",
                        "--ro-bind", "/srv/jclaw/workspace/main/server.js", "/srv/jclaw/workspace/main/server.js",
                        "--ro-bind", "/dev/null", "/home/op/.Xauthority",
                        "--ro-bind", "/dev/null", "/tmp/.java_pid4242"),
                mounts(HarnessSandbox.mainFenceLinuxArgv(List.of("true"), FENCE.withPrograms(SAMPLE),
                        Path.of("/tmp/.java_pid4242"), false, List.of(), List.of(Path.of("/home/op/.Xauthority")),
                        List.of())));
    }

    /**
     * The fence empties its folders over what the lock binds outside the workspaces, so each is empty to the command
     * whether a locked path is in it, there or not, or holds it.
     */
    @Test
    void theLinuxArgvEmptiesTheServicesFoldersOverThePathsItLocks() {
        var services = List.of("--tmpfs", "/run/user", "--perms", "0700", "--dir", "/run/user/1000",
                "--perms", "0700", "--tmpfs", "/tmp/tmux-1000");
        var fence = new HarnessSandbox.MainFence(List.of(Path.of("/srv/jclaw")), Path.of("/srv/jclaw/workspace"),
                List.of(Path.of("/srv/jclaw/data")), List.of(), 4242L);
        var lock = new ProgramLock(List.of(present(Path.of("/run/user/1000/gdm/Xauthority")), present(Path.of("/tmp")),
                new LockedPath(Path.of("/run/user/1000/bin/npx"), Shape.MISSING_FILE),
                present(Path.of("/home/op/bin/server.js")), present(WORKSPACE.resolve("server.js"))),
                List.of(Path.of("/run/user/1000/bin")), false);

        assertEquals(List.of("bwrap", "--unshare-user", "--dev-bind", "/", "/",
                        "--bind", "/run/user/1000/bin", "/run/user/1000/bin",
                        "--ro-bind", "/run/user/1000/gdm/Xauthority", "/run/user/1000/gdm/Xauthority",
                        "--ro-bind", "/tmp", "/tmp",
                        "--ro-bind", "/dev/null", "/run/user/1000/bin/npx",
                        "--ro-bind", "/home/op/bin/server.js", "/home/op/bin/server.js",
                        "--tmpfs", "/run/user", "--perms", "0700", "--dir", "/run/user/1000",
                        "--perms", "0700", "--tmpfs", "/tmp/tmux-1000",
                        "--ro-bind-try", "/srv/jclaw", "/srv/jclaw",
                        "--bind", "/srv/jclaw/workspace", "/srv/jclaw/workspace",
                        "--tmpfs", "/srv/jclaw/data",
                        "--ro-bind", "/srv/jclaw/workspace/main/server.js", "/srv/jclaw/workspace/main/server.js"),
                mounts(HarnessSandbox.mainFenceLinuxArgv(List.of("true"), fence.withPrograms(lock), null, false, services,
                        List.of(), List.of())));
    }

    /** Workspaces in a folder the fence empties are bound back over it, and what the lock holds in them after that. */
    @Test
    void theLinuxArgvLocksAPathInWorkspacesThatAreInAFolderItEmpties() {
        var workspaces = Path.of("/run/user/1000/jclaw/workspace");
        var server = workspaces.resolve("main/server.js");
        var fence = new HarnessSandbox.MainFence(List.of(), workspaces, List.of(), List.of(), 4242L);
        var lock = new ProgramLock(List.of(present(server)), List.of(workspaces.resolve("main")), false);

        assertEquals(List.of("bwrap", "--unshare-user", "--dev-bind", "/", "/", "--tmpfs", "/run/user",
                        "--bind", workspaces.toString(), workspaces.toString(),
                        "--bind", workspaces + "/main", workspaces + "/main",
                        "--ro-bind", server.toString(), server.toString()),
                mounts(HarnessSandbox.mainFenceLinuxArgv(List.of("true"), fence.withPrograms(lock), null, false,
                        List.of("--tmpfs", "/run/user"), List.of(), List.of())));
    }

    /** What {@code argv} asks bwrap for: what comes ahead of the check of its mounts, which the command follows. */
    private static List<String> mounts(List<String> argv) {
        return argv.subList(0, argv.indexOf("/bin/sh"));
    }

    /**
     * A pinned folder is bound ahead of the first folder above a cookie file that is deeper than it, the cookie folders
     * keeping their order, on each side of the workspaces' bind: a folder bound from the host after one inside it would
     * hide the inner one's bind.
     */
    @Test
    void pinnedFoldersAndCookieFoldersAreBoundOutermostFirstTogether() {
        var pins = new ProgramLock(List.of(), SAMPLE.pinned(), true);
        var argv = HarnessSandbox.mainFenceLinuxArgv(List.of("true"), FENCE.withPrograms(pins), null, false,
                List.of(), List.of(), List.of(Path.of("/home/op/.local/share"), Path.of("/srv/jclaw/workspace/main/.x")));
        assertEquals(List.of("bwrap", "--unshare-user", "--dev-bind", "/", "/",
                        "--bind", "/home/op/.local", "/home/op/.local",
                        "--dev-bind-try", "/home/op/.local/share", "/home/op/.local/share",
                        "--bind", "/home/op/.local/bin", "/home/op/.local/bin",
                        "--dev-bind-try", "/srv/jclaw/workspace/main/.x", "/srv/jclaw/workspace/main/.x",
                        "--ro-bind-try", "/srv/jclaw", "/srv/jclaw",
                        "--ro-bind-try", "/opt/play1", "/opt/play1",
                        "--ro-bind-try", "/home/op/.gradle", "/home/op/.gradle",
                        "--bind", "/srv/jclaw/workspace", "/srv/jclaw/workspace",
                        "--bind", "/srv/jclaw/workspace/main", "/srv/jclaw/workspace/main",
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

        var hiddenRule = "(deny file-read* file-write* file-mount (subpath \"" + runnerFiles + "\"))\n";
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

    @Test
    void aServersOwnFoldersAreOpenedInTheOrderGiven() {
        var data = Path.of("/srv/jclaw/data");
        var fence = new HarnessSandbox.MainFence(List.of(Path.of("/srv/jclaw")), Path.of("/srv/jclaw/workspace"),
                List.of(data), List.of(), 4242L);
        var own = List.of(data.resolve("z"), data.resolve("a"), data.resolve("m"));

        assertEquals(own, fence.withOwnFolders(own).ownFolders());
        assertEquals(own, fence.withOwnFolders(own.subList(0, 1)).withOwnFolders(own.subList(1, 3)).ownFolders());
        assertSame(fence, fence.withOwnFolders(List.of()));
    }

    /**
     * On Linux a sealed folder is bound onto itself read-only in the pins' order, outside the workspaces, inside them and
     * at their own folder alike, and each folder in it is bound back writable right after, ahead of any deeper bind. On
     * macOS, where a rule holds each entry, the seal changes nothing.
     */
    @Test
    void theLinuxArgvBindsASealedFolderReadOnlyAndTheFoldersInItWritable() {
        var workspaces = Path.of("/srv/jclaw/workspace");
        var fence = new HarnessSandbox.MainFence(List.of(Path.of("/srv/jclaw")), workspaces,
                List.of(Path.of("/srv/jclaw/data")), List.of(), 4242L);
        var links = Path.of("/home/op/links");
        var ahead = workspaces.resolve("main/ahead");
        var entries = List.of(new LockedPath(links.resolve("app"), Shape.LINK), absent(workspaces.resolve("later")),
                absent(ahead.resolve("npx")));
        var pinned = List.of(workspaces, links, workspaces.resolve("main"), ahead);
        var sealed = new ProgramLock(entries, pinned, List.of(
                new SealedFolder(links, List.of(links.resolve("a"), links.resolve("b"))),
                new SealedFolder(workspaces, List.of(workspaces.resolve("main"))), new SealedFolder(ahead, List.of())), false);

        assertEquals(List.of("bwrap", "--unshare-user", "--dev-bind", "/", "/",
                        "--ro-bind", "/home/op/links", "/home/op/links",
                        "--bind", "/home/op/links/a", "/home/op/links/a",
                        "--bind", "/home/op/links/b", "/home/op/links/b",
                        "--dev-bind-try", "/home/op/links/a/x", "/home/op/links/a/x",
                        "--ro-bind-try", "/srv/jclaw", "/srv/jclaw",
                        "--bind", "/srv/jclaw/workspace", "/srv/jclaw/workspace",
                        "--ro-bind", "/srv/jclaw/workspace", "/srv/jclaw/workspace",
                        "--bind", "/srv/jclaw/workspace/main", "/srv/jclaw/workspace/main",
                        "--bind", "/srv/jclaw/workspace/main", "/srv/jclaw/workspace/main",
                        "--ro-bind", "/srv/jclaw/workspace/main/ahead", "/srv/jclaw/workspace/main/ahead",
                        "--tmpfs", "/srv/jclaw/data"),
                mounts(HarnessSandbox.mainFenceLinuxArgv(List.of("true"), fence.withPrograms(sealed), null, false,
                        List.of(), List.of(), List.of(links.resolve("a/x")))));

        var tmux = Path.of("/private/var/t/jclaw-fence-4242-0123abcd");
        var workspacesPin = "(deny file-write-create file-write-unlink file-mount (literal \"/srv/jclaw/workspace\"))\n";
        var unsealed = HarnessSandbox.mainFenceMacosProfile(fence.withPrograms(new ProgramLock(entries, pinned, false)), tmux);
        assertTrue(unsealed.contains(workspacesPin), "the fence keeps the workspaces folder in place itself: " + unsealed);
        assertEquals(unsealed.replace(workspacesPin, ""),
                HarnessSandbox.mainFenceMacosProfile(fence.withPrograms(sealed), tmux).replace(workspacesPin, ""));
    }

    /** A lock pins what it seals itself, in the pins' order, on the fence and a confined run alike. */
    @Test
    void aSealedFolderIsBoundReadOnlyThoughNoPinNamesIt() {
        var sealed = WORKSPACE.resolve("links");
        var lock = new ProgramLock(List.of(new LockedPath(sealed.resolve("app"), Shape.LINK)),
                List.of(WORKSPACE.resolve("links/a/b")), List.of(new SealedFolder(sealed, List.of(sealed.resolve("a")))), false);
        var bound = List.of("--ro-bind", sealed.toString(), sealed.toString(), "--bind", sealed + "/a", sealed + "/a",
                "--bind", sealed + "/a/b", sealed + "/a/b");

        assertEquals(List.of(sealed, sealed.resolve("a/b")), lock.pinned());
        var fenced = mounts(HarnessSandbox.mainFenceLinuxArgv(List.of("true"), FENCE.withPrograms(lock), null, false,
                List.of(), List.of(), List.of()));
        var at = fenced.indexOf(sealed.toString()) - 1;
        assertEquals(bound, fenced.subList(at, at + bound.size()));
        var confined = mounts(HarnessSandbox.linuxArgv(List.of("true"), WORKSPACE.toFile(), List.of(), "/h/op", List.of(),
                false, false, List.of(), HarnessSandbox.LinuxPids.SHARED, lock));
        assertEquals(bound, confined.subList(confined.size() - bound.size(), confined.size()));
    }

    /**
     * Each folder in a sealed one makes every start slower, so a lock whose sealed folders hold too many is refused, on
     * the fence and a confined run alike, naming the folder that holds the most and how to do without its seal; one at the
     * limit is not.
     */
    @Test
    void sealedFoldersHoldingTooManyFoldersAreRefusedByName() {
        var limit = HarnessSandbox.MAX_FOLDERS_IN_SEALED;
        var few = new SealedFolder(WORKSPACE.resolve("few"), foldersIn(WORKSPACE.resolve("few"), 2));
        var many = WORKSPACE.resolve("many");
        var atLimit = new ProgramLock(List.of(), List.of(),
                List.of(few, new SealedFolder(many, foldersIn(many, limit - 2))), false);
        var over = new ProgramLock(List.of(absent(many.resolve("npx"))), List.of(),
                List.of(few, new SealedFolder(many, foldersIn(many, limit - 1))), false);

        assertEquals(limit, fencedArgv(FENCE.withPrograms(atLimit)).stream()
                .filter(a -> a.startsWith(many + "/") || a.startsWith(few.folder() + "/")).distinct().count());
        var refusal = "the sandbox cannot protect " + many + ", a read-only folder a loosened MCP server starts through: it"
                + " holds 299 folders, and the sandbox can keep 300 writable in all. Make it writable (chmod u+w), and JClaw"
                + " protects the server without it";
        assertBothRunsAreRefused(refusal, over, WORKSPACE);
    }

    /**
     * What a sealed folder holds is bound back writable, so one JClaw may not list is refused by name: each folder in it
     * would otherwise turn read-only with nothing said.
     */
    @Test
    void aSealedFolderJClawMayNotListIsRefusedByName() throws IOException {
        var dark = Files.createDirectories(root.resolve("dark"));
        Files.createDirectories(dark.resolve("inside"));
        Files.setPosixFilePermissions(dark, PosixFilePermissions.fromString("--x--x--x"));
        try {
            assumeFalse(Files.isReadable(dark), "a process that reads any folder, as root does, lists this one");
            assertBothRunsAreRefused("the sandbox cannot protect what is in " + dark + " for an MCP server that runs with"
                    + " fewer limits: JClaw may not list that folder. Make it readable to JClaw's user (chmod u+r)",
                    new ProgramLock(List.of(absent(dark.resolve("npx"))), List.of(),
                            List.of(new SealedFolder(dark, List.of())), false), root);
        } finally {
            Files.setPosixFilePermissions(dark, PosixFilePermissions.fromString("rwx------"));
        }
    }

    /** The Main Agent's fenced run and one confined to {@code writeRoot} are refused under {@code lock}, saying {@code refusal}. */
    private static void assertBothRunsAreRefused(String refusal, ProgramLock lock, Path writeRoot) {
        assertEquals(refusal, assertThrows(HarnessSandbox.ProgramLockException.class,
                () -> fencedArgv(FENCE.withPrograms(lock))).getMessage());
        assertEquals(refusal, assertThrows(HarnessSandbox.ProgramLockException.class,
                () -> HarnessSandbox.linuxArgv(List.of("true"), writeRoot.toFile(), List.of(), "/h/op", List.of(), false,
                        false, List.of(), HarnessSandbox.LinuxPids.SHARED, lock)).getMessage());
    }

    private static List<String> fencedArgv(HarnessSandbox.MainFence fence) {
        return HarnessSandbox.mainFenceLinuxArgv(List.of("true"), fence, null, false, List.of(), List.of(), List.of());
    }

    private static List<Path> foldersIn(Path folder, int count) {
        return IntStream.range(0, count).mapToObj(i -> folder.resolve("d" + i)).toList();
    }

    // ===== the Main Agent's commands under shell.sandbox, and a custom agent's (JF-791) =====

    /** An agent's workspace, a confined run's write root. */
    private static final Path WORKSPACE = Path.of("/srv/jclaw/workspace/main");

    /** {@link #SAMPLE} in Seatbelt rules, as the Main Agent's fence writes them. */
    private static final String SAMPLE_MAC_RULES = """
            (deny file-write* file-mount file-link (subpath "/home/op/.nvm/versions/node/v24"))
            (deny file-write* file-mount file-link (subpath "/home/op/bin/server.js"))
            (deny file-write* file-mount file-link (subpath "/home/op/.local/bin/npx"))
            (deny file-write* file-mount file-link (subpath "/home/op/.npm"))
            (deny file-write* file-mount file-link (subpath "/srv/jclaw/workspace/main/server.js"))
            (deny file-write-create file-write-unlink file-mount (literal "/home/op/.local"))
            (deny file-write-create file-write-unlink file-mount (literal "/home/op/.local/bin"))
            (deny file-write-create file-write-unlink file-mount (literal "/srv/jclaw/workspace/main"))
            """;

    /** The rule a confined profile follows its write grants and socket rules with. */
    private static final String SCREEN_FOLDERS = """
            (deny file-read* file-write* file-link network-outbound (regex #"^/private/tmp/screens(/|$)") (regex #"/\\.screen(/|$)"))
            """;

    /**
     * On macOS a run {@code shell.sandbox} confines, and a custom agent's, may write the shared temp folders besides its
     * workspace, so it gets every locked path and pinned folder, as the fence does, after its write grants.
     */
    @Test
    void theConfinedMacProfilesLockEveryPathAndPinEachFolderAfterTheirWriteGrants() {
        var hidden = List.of(Path.of("/srv/jclaw/data"));
        var folders = new HarnessSandbox.MacUserFolders(Path.of("/private/var/folders/x1/y.z/0"),
                Path.of("/private/var/folders/x1/y.z/T"), Path.of("/private/var/folders/x1/y.z/C"));
        var attach = "jclaw-00000000000000ff";
        var keyConfined = HarnessSandbox.keyConfinedMacosProfile(WORKSPACE.toFile(), List.of(), "/h/op", hidden, false,
                List.of(), folders, attach, 4242L);
        assertEquals(keyConfined.replace(SCREEN_FOLDERS, SAMPLE_MAC_RULES + SCREEN_FOLDERS),
                HarnessSandbox.keyConfinedMacosProfile(WORKSPACE.toFile(), List.of(), "/h/op", hidden, false, List.of(),
                        folders, attach, 4242L, SAMPLE));

        var ownTemp = "/private/var/folders/x1/y.z/T/jclaw-0a1b2c3d";
        var custom = HarnessSandbox.customAgentMacosProfile(WORKSPACE.toFile(), "/h/op", hidden, false, List.of(), ownTemp);
        assertEquals(custom.replace(SCREEN_FOLDERS, SAMPLE_MAC_RULES + SCREEN_FOLDERS),
                HarnessSandbox.customAgentMacosProfile(WORKSPACE.toFile(), "/h/op", hidden, false, List.of(), ownTemp,
                        SAMPLE));
    }

    /**
     * On Linux a confined run writes on the host only in its workspace, so only what lies there is locked: each pinned
     * folder bound onto itself right after the workspace's bind, ahead of the hidden folders' tmpfs, and each path bound
     * read-only after them, by its shape. The workspace itself is a mount point already, and a path outside it is
     * neither writable nor, under the empty home folder, to be shown.
     */
    @Test
    void aConfinedRunsLinuxArgvPinsFoldersInItsWorkspaceAfterItsBindAndLocksPathsThereLast() {
        var lock = new ProgramLock(List.of(present(Path.of("/srv/opt/node/bin/node")),
                present(WORKSPACE.resolve("srv/server.js")), new LockedPath(WORKSPACE.resolve("srv/link.js"), Shape.LINK),
                new LockedPath(WORKSPACE.resolve(".npmrc"), Shape.MISSING_FILE),
                new LockedPath(WORKSPACE.resolve("node_modules"), Shape.ABSENT),
                new LockedPath(WORKSPACE.resolve(".npm"), Shape.MISSING_FOLDER),
                present(Path.of("/srv/jclaw/workspace/other/server.js"))),
                List.of(Path.of("/srv/opt"), Path.of("/srv/jclaw/workspace"), WORKSPACE, WORKSPACE.resolve("srv"),
                        WORKSPACE.resolve("srv/lib")), true);
        var main = WORKSPACE.toString();

        assertEquals(List.of("bwrap", "--ro-bind", "/", "/", "--dev", "/dev", "--tmpfs", "/tmp", "--proc", "/proc",
                        "--tmpfs", "/h/op",
                        "--bind", main, main,
                        "--bind", main + "/srv", main + "/srv",
                        "--bind", main + "/srv/lib", main + "/srv/lib",
                        "--tmpfs", "/srv/jclaw/data",
                        "--ro-bind", main + "/srv/server.js", main + "/srv/server.js",
                        "--ro-bind", "/dev/null", main + "/.npmrc",
                        "--tmpfs", main + "/.npm", "--remount-ro", main + "/.npm"),
                mounts(HarnessSandbox.linuxArgv(List.of("true"), WORKSPACE.toFile(), List.of(), "/h/op",
                        List.of(Path.of("/srv/jclaw/data")), false, false, List.of(), HarnessSandbox.LinuxPids.SHARED,
                        lock)));
    }

    /**
     * A custom agent's workspace is bound back beneath the hidden workspaces folder, after its tmpfs, so its pins
     * follow it there, and its {@code skills/} is bound onto itself ahead of a pin inside it, which that bind would
     * otherwise hide. A path in a built-in skill, read-only already, is left as it is.
     */
    @Test
    void aCustomAgentsPinsFollowItsWorkspaceBoundBackAndItsSkillsFolderGoesFirst() throws IOException {
        var agent = root.resolve("workspace/a");
        var skills = agent.resolve("skills").toString();
        var builtIn = withBuiltInSkills(agent);
        var lock = new ProgramLock(List.of(present(agent.resolve("skills/mine/server.js")),
                present(agent.resolve("skills/jclaw-api/tool.js"))),
                List.of(agent.getParent(), agent, agent.resolve("skills"), agent.resolve("skills/mine"),
                        agent.resolve("skills/jclaw-api/x")), true);

        var argv = HarnessSandbox.customAgentLinuxArgv(List.of("true"), agent.toFile(), List.of(), "/h/op",
                new HarnessSandbox.LinuxLimits(List.of(Path.of("/srv/jclaw/data"), agent.getParent()), false, false,
                        List.of(), HarnessSandbox.LinuxPids.SHARED, lock));

        var expected = new ArrayList<>(List.of("bwrap", "--unshare-user", "--ro-bind", "/", "/", "--dev", "/dev",
                "--tmpfs", "/tmp", "--proc", "/proc", "--tmpfs", "/h/op", "--tmpfs", "/srv/jclaw/data",
                "--tmpfs", agent.getParent().toString(),
                "--bind", agent.toString(), agent.toString(),
                "--bind-try", skills, skills,
                "--bind", skills, skills,
                "--bind", skills + "/mine", skills + "/mine"));
        for (var folder : builtIn) expected.addAll(List.of("--ro-bind-try", folder, folder));
        expected.addAll(List.of("--ro-bind", skills + "/mine/server.js", skills + "/mine/server.js"));
        assertEquals(expected, mounts(argv));
    }

    /** The folders of the built-in skills in {@code agent}, made there. */
    private static List<String> withBuiltInSkills(Path agent) throws IOException {
        var folders = HarnessSandbox.builtInSkillFolders(agent.toFile());
        for (var folder : folders) Files.createDirectories(Path.of(folder));
        return folders;
    }

    /**
     * A confined run's sealed folders are bound read-only right after its workspace's bind, the workspace itself among
     * them, each with the folders in it bound back writable; and a custom agent's {@code skills/}, sealed, is bound onto
     * itself ahead of the seal, which that bind would otherwise undo.
     */
    @Test
    void aConfinedRunsSealedFoldersAreBoundReadOnlyAfterItsWorkspacesBind() throws IOException {
        var agent = root.resolve("workspace/a");
        var skills = agent.resolve("skills");
        var builtIn = withBuiltInSkills(agent);
        var hidden = List.of(Path.of("/srv/jclaw/data"), agent.getParent());
        var sealedSkills = new SealedFolder(skills, List.of(skills.resolve("mine")));
        var lock = new ProgramLock(List.of(new LockedPath(agent.resolve("run"), Shape.LINK), absent(skills.resolve("x"))),
                List.of(agent.getParent(), agent, skills),
                List.of(new SealedFolder(agent, List.of(agent.resolve(".exec"), skills)), sealedSkills), true);

        var a = agent.toString();
        var expected = new ArrayList<>(List.of("bwrap", "--ro-bind", "/", "/", "--dev", "/dev", "--tmpfs", "/tmp",
                "--proc", "/proc", "--tmpfs", "/h/op", "--tmpfs", "/srv/jclaw/data", "--tmpfs", agent.getParent().toString(),
                "--bind", a, a,
                "--ro-bind", a, a, "--bind", a + "/.exec", a + "/.exec", "--bind", a + "/skills", a + "/skills",
                "--ro-bind", a + "/skills", a + "/skills", "--bind", a + "/skills/mine", a + "/skills/mine"));
        for (var folder : builtIn) expected.addAll(List.of("--ro-bind-try", folder, folder));
        assertEquals(expected, mounts(HarnessSandbox.linuxArgv(List.of("true"), agent.toFile(), builtIn, "/h/op", hidden,
                false, false, List.of(), HarnessSandbox.LinuxPids.SHARED, lock)));

        var onlySkills = new ProgramLock(lock.locked(), lock.pinned(), List.of(sealedSkills), true);
        var argv = HarnessSandbox.customAgentLinuxArgv(List.of("true"), agent.toFile(), List.of(), "/h/op",
                new HarnessSandbox.LinuxLimits(hidden, false, false, List.of(), HarnessSandbox.LinuxPids.SHARED, onlySkills));
        assertEquals(List.of("--bind", a, a, "--bind-try", a + "/skills", a + "/skills",
                        "--ro-bind", a + "/skills", a + "/skills", "--bind", a + "/skills/mine", a + "/skills/mine"),
                argv.subList(argv.indexOf(a) - 1, argv.indexOf("--ro-bind-try")));
    }

    /**
     * Left out of a confined run's lock on Linux, where a bind from the host would show what its sandbox hides: a path
     * in, or holding, a hidden folder inside the workspace, and a pin in one; and the whole lock where a hidden folder is
     * the workspace itself.
     */
    @Test
    void aConfinedRunLocksNothingInsideAFolderItsSandboxHides() {
        var secret = WORKSPACE.resolve(".secret");
        var lock = new ProgramLock(List.of(present(WORKSPACE.resolve("server.js")), present(secret.resolve("x.js")),
                present(WORKSPACE)),
                List.of(WORKSPACE.resolve("srv"), secret.resolve("y")), false);

        assertEquals(new ProgramLock(List.of(present(WORKSPACE.resolve("server.js"))), List.of(WORKSPACE.resolve("srv")),
                false), HarnessSandbox.confinedLinuxLock(lock, WORKSPACE.toFile(), List.of(), "/h/op", List.of(secret)));
        assertEquals(new ProgramLock(List.of(), List.of(), false),
                HarnessSandbox.confinedLinuxLock(lock, WORKSPACE.toFile(), List.of(), "/h/op", List.of(WORKSPACE)));
        assertEquals(new ProgramLock(List.of(present(WORKSPACE.resolve("server.js")), present(secret.resolve("x.js")),
                        present(WORKSPACE)), List.of(WORKSPACE.resolve("srv"), secret.resolve("y")), false),
                HarnessSandbox.confinedLinuxLock(lock, WORKSPACE.toFile(), List.of(), "/h/op", List.of()),
                "with nothing hidden, everything in the workspace is locked");
    }
}
