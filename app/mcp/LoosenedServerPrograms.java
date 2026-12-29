package mcp;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import models.JsonCredential;
import models.McpServer;
import org.jspecify.annotations.Nullable;
import services.McpServerService;
import services.Tx;
import services.WorkspaceFiles;
import tools.HarnessSandbox;
import tools.HarnessSandbox.LockedPath;
import tools.HarnessSandbox.LockedPath.Shape;
import tools.HarnessSandbox.ProgramLock;
import tools.HarnessSandbox.SealedFolder;
import utils.SandboxHiddenRoots;
import utils.SubprocessEnv;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

/**
 * What a loosened stdio MCP server's start runs (JF-731). While a server runs without the fence, may read files in
 * JClaw's own folders or may open apps, only the operator changes how it starts ({@link McpServerFence#startChangeRefusal}),
 * but the files it starts from may sit where the Main Agent's commands write: a command that changed them would have
 * the server run its code, at the next start, with what the operator let the server do (measured on macOS and Linux).
 * The operator's ruling (JF-731, 2026-12-07) locks them for every process behind the Main Agent's fence: its commands,
 * a stdio server the operator has not loosened, which the Main Agent can start with a command of its own, and a loosened
 * server still behind the fence, for every other loosened server's program; the commands {@code shell.sandbox} confines
 * and a custom agent's lock them too, where they could write them (JF-791); and every agent tool that writes a path
 * the model picks refuses them ({@link #refusesWrite}).
 *
 * <p>Locked: the command, what env runs where the command is env, and each interpreter a {@code #!} line names, as the
 * server's {@code PATH} finds them, or the one env's words give (for a server run unfenced, JClaw's own too for the
 * command, which the JDK looks up there), and the same name in every {@code PATH} folder ahead of where it was found, so
 * no program of a command's own comes first; a program in a {@code bin} folder
 * locks the installation above it, unless that holds many programs' ({@link #SHARED_PREFIXES}, {@link #SHARED_IN_HOME},
 * the home folder), and in a conda environment its {@code bin} and {@code lib}; each argument naming a file, the server's
 * own or a {@code #!} line's, whose words count as a server's command does here and below (JF-859); a folder uv's
 * {@code --directory} or {@code --project} or npm's {@code --prefix} names, as option or setting, that is not there yet,
 * whole; for npm's and uv's runners their caches, settings and project files, npm's global packages and the Python uv
 * runs a tool with, and the Python a uv run names by its absolute path; and every link a lookup of one of these passes
 * through, a folder's included. On Linux no mount holds a link in place or keeps a file that is not there yet
 * from being made, so there the server's own start is refused instead ({@link #startRefusal}, JF-797). Not loosened at
 * all (JF-799): a server whose command is a shell given a command line ({@link #commandLineRefusal}), since the lock
 * would read the shell and not what the line runs, and a uv run whose Python no absolute path names
 * ({@link #uvPythonRefusal}); nor, since JF-859, one that starts through a script whose {@code #!} line runs either, or
 * does not say for certain which program env runs ({@link #shebangRefusal}). Not locked, as the operator accepted
 * (JF-731, JF-799): code such a program loads from elsewhere, such as a module beside a script, a {@code .pth} file in
 * the user's site-packages or a module {@code python -m} names; a program a runner other than npm's and uv's starts; and
 * a file an argument names that is not there yet, since no rule tells which free-form arguments name files. Accepted under the operator's rule of gating only
 * what is cheap to reach and escalates, each needing the operator's own server settings or a narrow moment (JF-799): a
 * shell or uv behind a wrapper other than env, such as {@code nice}, {@code busybox}, {@code npx -c} or
 * {@code uv run sh -c}; a foreground command and a server the operator has not loosened, which
 * {@link McpServerFence#runningProcessesRefusal} does not count, and a process started between that count and the save;
 * a process the count misses, since it finds each by the output file it holds on descriptor 4; and a server loosened
 * with a shell command line, or a uv run that leaves its Python to uv, before JF-799, or through such a script before
 * JF-859 or changed to one since, until a save loosens it again or changes how it starts.
 */
public final class LoosenedServerPrograms {

    /** How many {@code #!} lines deep a program's interpreters are followed. */
    private static final int INTERPRETER_DEPTH = 4;

    /**
     * Whether this is macOS, whose volumes take a name in any letter case as the same name unless made otherwise; on a
     * Mac volume that does not, a case variant is refused needlessly, never let through.
     */
    private static final boolean MAC = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("mac");

    private static final boolean LINUX = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("linux");

    private static final int MAC_SHEBANG_BYTES = 512;
    private static final int LINUX_SHEBANG_BYTES = 256;

    /**
     * The longest {@code #!} line the kernel reads, its newline included: 512 bytes on macOS, where a longer one does
     * not start (ENOEXEC, measured on macOS 27.2.1), and Linux's 256, past which it starts the interpreter only when
     * that word ends inside them.
     */
    public static final int SHEBANG_BYTES = MAC ? MAC_SHEBANG_BYTES : LINUX_SHEBANG_BYTES;

    private static final Pattern SPACES_OR_TABS = Pattern.compile("[ \t]+");

    /**
     * How many links one path's lookup is followed through: as many as Linux follows, where macOS follows 32 (each
     * started a program through that many links and refused one more). On a Mac the rest lock links no start goes through.
     */
    private static final int LINK_DEPTH = 40;

    /** execvp's search path where the environment has none: macOS's {@code _PATH_DEFPATH}. */
    private static final String DEFAULT_PATH = "/usr/bin:/bin";

    /** npm's programs by the name of the file: its npx-cli.js runs as npx under any name (npm 11.21.3 and 12.2.1). */
    private static final Map<String, String> NPM_RUNNERS =
            Map.of("npx", "npx", "npm", "npm", "npx-cli.js", "npx", "npm-cli.js", "npm");
    private static final Map<String, String> UV_RUNNERS = Map.of("uvx", "uvx", "uv", "uv");

    /**
     * The options of uvx, uv tool run and uv run, uv's own among them, from each one's {@code --help} in uv 0.9.9 and
     * 0.13.7, which gave every option one shape, and the hidden ones both took: those that take a value, from the next
     * word, after {@code =} or, for a letter, from the rest of its cluster; and those that take none. The modes are read
     * as one, since clap refused an option of another mode, so a start this reads wrongly does not run.
     */
    private static final Set<String> UV_VALUE_OPTIONS = Set.of(
            "--allow-insecure-host", "--build-constraints", "--cache-dir", "--color", "--config-file",
            "--config-setting", "--config-settings-package", "--constraints", "--default-index", "--directory",
            "--env-file", "--exclude-newer", "--exclude-newer-package", "--extra", "--extra-index-url", "--find-links",
            "--fork-strategy", "--from", "--group", "--index", "--index-strategy", "--index-url", "--keyring-provider",
            "--link-mode", "--no-binary-package", "--no-build-isolation-package", "--no-build-package",
            "--no-editable-package", "--no-extra", "--no-group", "--no-sources-package", "--only-group", "--overrides",
            "--package", "--prerelease", "--prerelease-package", "--preview-features", "--project", "--python",
            "--python-fetch", "--python-platform", "--python-preference", "--refresh-package", "--reinstall-package",
            "--resolution", "--torch-backend", "--upgrade-group", "--upgrade-package", "--with", "--with-editable",
            "--with-requirements");
    private static final Set<String> UV_SWITCHES = Set.of(
            "--active", "--all-extras", "--all-groups", "--all-packages", "--compile-bytecode", "--exact", "--frozen",
            "--gui-script", "--help", "--isolated", "--lfs", "--locked", "--managed-python", "--module", "--native-tls",
            "--no-binary", "--no-build", "--no-build-isolation", "--no-cache", "--no-config", "--no-default-groups",
            "--no-dev", "--no-editable", "--no-env-file", "--no-index", "--no-managed-python", "--no-preview",
            "--no-progress", "--no-project", "--no-python-downloads", "--no-require-build-hashes", "--no-sources",
            "--no-sync", "--offline", "--only-dev", "--preview", "--quiet", "--refresh", "--reinstall",
            "--require-build-hashes", "--script", "--system-certs", "--upgrade", "--verbose", "--version");
    private static final String UV_VALUE_LETTERS = "bCcfiPpw";
    private static final String UV_SWITCH_LETTERS = "hmnqsUVv";

    /**
     * Folders that hold many programs' {@code bin} folders, where a program found directly in theirs locks only its own
     * file: locking the whole would take package managers and every other program there from the Main Agent.
     */
    private static final Set<String> SHARED_PREFIXES =
            Set.of("/", "/usr", "/usr/local", "/opt/homebrew", "/home/linuxbrew/.linuxbrew");

    /**
     * The same in the home folder: {@code ~/.local}, and Go's, Cargo's, Bun's and Deno's folders, which keep each
     * program in one file beside the packages and caches the Main Agent's own builds write. Volta's is not one: its
     * programs are shims that run what its {@code tools} folder holds, so it is locked whole.
     */
    private static final List<String> SHARED_IN_HOME = List.of(".local", "go", ".cargo", ".bun", ".deno");

    /**
     * What every conda environment holds; its programs and the libraries they run are in its {@code bin} and
     * {@code lib}, and its other folders are other environments and the package cache, which conda writes for the Main
     * Agent's own work too.
     */
    private static final String CONDA_META = "conda-meta";

    /**
     * The names env is installed under, and beside a system env of another make: GNU's is {@code genv} from Homebrew and
     * MacPorts and {@code gnuenv} on Ubuntu 26.04, uutils' {@code uu-env} from Homebrew, MacPorts and Arch, and
     * {@code uenv} from Homebrew before 2026.
     */
    private static final Set<String> ENV_NAMES = Set.of("env", "genv", "gnuenv", "uu-env", "uenv");

    private static final String MAC_ENV = "/usr/bin/env";
    private static final Set<String> GNU_ENV_NAMES = Set.of("genv", "gnuenv");

    /**
     * env's one-letter options that take a value, the rest of their cluster or the next word, GNU's, uutils' and macOS's
     * alike: {@code -a} names the program's argv[0], {@code -C} a folder, {@code -f} a file of variables, {@code -P} the
     * folders to look the program up in, {@code -S} a string to split, {@code -u} a variable to unset, {@code -L} and
     * {@code -U} a user.
     */
    private static final String ENV_VALUE_LETTERS = "aCfPSuLU";

    /** env's one-letter options that take none: {@code -i} clears the environment, {@code -0} and {@code -v} only print. */
    private static final String ENV_SWITCH_LETTERS = "0iv";

    /**
     * The long options of GNU's and uutils' env by the letter each stands for, {@code v} for one that changes neither the
     * program nor where it is looked up; getopt also takes a name shortened while unique.
     */
    private static final List<Map.Entry<String, Character>> ENV_LONG_OPTIONS = List.of(Map.entry("split-string", 'S'),
            Map.entry("chdir", 'C'), Map.entry("unset", 'u'), Map.entry("argv0", 'a'), Map.entry("file", 'f'),
            Map.entry("ignore-environment", 'i'), Map.entry("null", '0'), Map.entry("debug", 'v'),
            Map.entry("block-signal", 'v'), Map.entry("default-signal", 'v'), Map.entry("ignore-signal", 'v'),
            Map.entry("list-signal-handling", 'v'));

    private static final String ENV_SPLIT_STRING = "--split-string";

    /**
     * How a word that gives {@code -S} its string starts where uutils 0.10.0's env splits it too: it looks for these
     * ahead of reading its options, so it leaves {@code -iS}, {@code -vvvS} and a shortened {@code --split} unsplit, and
     * splits one that is another option's value, or that follows a string which named the program.
     */
    private static final List<String> ENV_SPLIT_WORDS = List.of("-S", "-vS", "-vvS", ENV_SPLIT_STRING);

    /** What parts the words of env's {@code -S} string. */
    private static final String SPLIT_BLANKS = " \t\n\u000b\f\r";

    /** The characters env's {@code -S} string takes after a backslash, and at the same place what each stands for. */
    private static final String SPLIT_ESCAPES = "\"'\\$#_fnrtv";
    private static final String SPLIT_ESCAPED = "\"'\\$# \f\n\r\t\u000b";

    /**
     * How a shell's own arguments give it a command line in place of a script: a letter of {@code commandLetters} in an
     * option cluster, or a long option {@code commandLong} names or starts; and the letters and long options that take a
     * word as their value, which is then no script. bash and dash give each value letter in a cluster the next word,
     * where zsh, ksh and fish give the first the rest of the cluster, or the next word where none is left: both
     * readings are tried, so at worst a script is taken for a value and its server refused. A shell not run here is
     * read to the end of its arguments ({@code optionsEndAtScript} false), since where its script ends its options is
     * not known.
     */
    private record ShellSyntax(String commandLetters, String valueLetters, List<String> commandLong,
            List<String> valueLong, boolean optionsEndAtScript) {}

    private static final ShellSyntax POSIX_SHELL =
            new ShellSyntax("c", "oO", List.of(), List.of("rcfile", "init-file", "emulate", "profile"), true);

    /**
     * Shells, by the names they are installed under, and how each is given a command line. fish's are as fish 4.2.1
     * took them, long options shortened as far as they stay unique; ksh93's {@code -R} names a file and mksh's
     * {@code -T} a terminal, yash's {@code --profile} a file (ksh93's measured, the others from their manuals). nu,
     * elvish, xonsh, osh, ysh, rc and es were not run here, so any of their command options anywhere among the
     * arguments counts.
     */
    private static final Map<String, ShellSyntax> SHELLS = shells();

    /**
     * pwsh's options that give it a command line, by any start of the name, any case and one or two dashes, and its
     * own short forms, as its documentation (about_Pwsh, 7.7) lists them: pwsh was not run here.
     */
    private static final List<String> PWSH_COMMAND = List.of("command", "commandwithargs", "encodedcommand", "cwa", "ec");

    /** pwsh's options that take the next word as their value, by a start of the name at least two letters long. */
    private static final List<String> PWSH_VALUE = List.of("configurationfile", "configurationname", "custompipename",
            "executionpolicy", "inputformat", "outputformat", "settingsfile", "windowstyle", "workingdirectory");

    /** pwsh's one-letter and other short forms of those. */
    private static final Set<String> PWSH_VALUE_SHORT = Set.of("o", "w", "ep", "if", "of", "wd");

    /** The names pwsh is installed under. */
    private static final Set<String> PWSH = Set.of("pwsh", "pwsh-preview", "powershell");

    private static final Set<String> SHELL_NAMES =
            Stream.concat(SHELLS.keySet().stream(), PWSH.stream()).collect(Collectors.toUnmodifiableSet());

    /** Where execvp looks with no {@code PATH}: macOS's {@code _PATH_DEFPATH}, and glibc's two folders the other way round. */
    private static final String EXECVP_DEFAULT_PATH = "/usr/bin:/bin";

    /**
     * npx's options that take no next word: npm 12.2.1's npx-cli.js lists {@code --yes}, {@code --quiet} and
     * {@code --no-install} as switches, and expands {@code -y} to {@code --yes} and {@code -q} to an option with its value.
     */
    private static final Set<String> NPX_SWITCHES = Set.of("-y", "--yes", "-q", "--quiet", "--no-install");

    /** npm's options that take the next word as their value, which is then no package. */
    private static final Set<String> NPM_OPTIONS_WITH_VALUE = Set.of("--cache", "--prefix", "-C", "--userconfig",
            "--globalconfig", "-p", "--package", "-c", "--call", "--registry", "-w", "--workspace", "--loglevel");

    /**
     * npm's files in a project folder (npm 12.2.1): it takes the nearest folder at or above where it runs holding a
     * {@code package.json} or {@code node_modules} as the project, or one further up whose {@code package.json} names
     * that one a workspace, reads its {@code .npmrc}, and npx runs a {@code node_modules/.bin} program there before any
     * it downloads. An empty {@code .npmrc} sets nothing, while an empty {@code package.json} or {@code node_modules}
     * would make its folder the project, so those two are made nowhere ({@link Shape#ABSENT}).
     */
    private static final List<Map.Entry<String, Shape>> NPM_PROJECT_FILES = List.of(Map.entry(".npmrc", Shape.MISSING_FILE),
            Map.entry("package.json", Shape.ABSENT), Map.entry("node_modules", Shape.ABSENT));

    /**
     * uv's files in a project folder: {@code uv run} takes its settings from the nearest {@code uv.toml} or
     * {@code pyproject.toml} at or above where it runs, its Python from a {@code .python-version} there, and runs the
     * project's {@code .venv} as its {@code uv.lock} pins it. Every one is {@link Shape#ABSENT}: uv stops at the first
     * folder holding a {@code uv.toml}, empty or not, and reads it instead of a {@code pyproject.toml}'s
     * {@code [tool.uv]} beside it (uv's configuration-files documentation), so an empty one would drop those settings.
     */
    private static final List<Map.Entry<String, Shape>> UV_PROJECT_FILES = List.of(Map.entry("uv.toml", Shape.ABSENT),
            Map.entry("pyproject.toml", Shape.ABSENT), Map.entry("uv.lock", Shape.ABSENT),
            Map.entry(".python-version", Shape.ABSENT), Map.entry(".venv", Shape.ABSENT));

    /**
     * uvx's: unlike {@code uv run}, it reads no {@code .python-version} in the folder it starts from or any above (uv
     * 0.9.9, measured 2026-12-08), so one there neither changes what it runs nor refuses its start.
     */
    private static final List<Map.Entry<String, Shape>> UVX_PROJECT_FILES = UV_PROJECT_FILES.stream()
            .filter(e -> !".python-version".equals(e.getKey())).toList();

    private LoosenedServerPrograms() {}

    /**
     * A loosened server's start as the transport makes it.
     *
     * @param env         the server's whole environment: JClaw's filtered one with the server's own over it
     * @param runUnfenced whether the JDK starts the command itself, finding it through JClaw's own {@code PATH}
     */
    public record Start(String command, List<String> args, Map<String, String> env, boolean runUnfenced) {}

    /**
     * What a start is resolved against.
     *
     * @param home          the home folder, canonical: never locked, nor any folder above it
     * @param jclawPath     JClaw's own {@code PATH}
     * @param workingFolder the folder a server starts in, JClaw's own, against which a relative path resolves
     * @param uid           the user the processes the lock holds run as, JClaw's
     */
    public record Host(Path home, String jclawPath, Path workingFolder, long uid) {

        /** The host with the lock held against JClaw's own user. */
        public Host(Path home, String jclawPath, Path workingFolder) {
            this(home, jclawPath, workingFolder, HarnessSandbox.uid());
        }

        static Host current() {
            var path = System.getenv("PATH");
            return new Host(SandboxHiddenRoots.canonical(System.getProperty("user.home", "/")),
                    path == null ? DEFAULT_PATH : path, SandboxHiddenRoots.canonical(System.getProperty("user.dir", "/")));
        }
    }

    /**
     * A loosened server's start as its settings make it, {@code configured} naming the variables its own settings set,
     * which stand over runner files JClaw gives it.
     */
    public record Loosened(long id, Start start, Set<String> configured) {}

    /**
     * How a loosened server that still runs behind the fence starts: under every other loosened server's lock, so it
     * cannot change what one trusted more widely runs; and with {@code runnerFiles} over its environment where its npm or
     * uv runner would otherwise write what another loosened server's start runs, as a shared cache is ({@link #asTheyRun}),
     * in {@code ownFolders}, which every sandbox hides and its fence opens to it alone.
     */
    public record OwnStart(ProgramLock lock, Map<String, String> runnerFiles, List<Path> ownFolders) {}

    /**
     * The lock for this install now: the loosened stdio servers' starts, enabled or not, since the Main Agent may turn a
     * server on, kept as the Main Agent's fence keeps them ({@link HarnessSandbox.MainFence#withPrograms}).
     */
    public static ProgramLock current() {
        var servers = Tx.run(LoosenedServerPrograms::loosened);
        if (servers.isEmpty()) return ProgramLock.NONE;
        var host = Host.current();
        var fence = mainFence();
        return fence.withPrograms(lockFor(asTheyRun(servers, host, ownRunnerRoot()), host, fence::mayLock)).programs();
    }

    /** {@code server}'s start, where the operator has loosened it but it still runs behind the fence. */
    public static OwnStart startFor(McpServer server) {
        var servers = Tx.run(LoosenedServerPrograms::loosened);
        var host = Host.current();
        var ownRoot = ownRunnerRoot();
        var running = asTheyRun(servers, host, ownRoot);
        var others = new ArrayList<Start>();
        var own = false;
        for (int i = 0; i < servers.size(); i++) {
            var s = servers.get(i);
            if (Objects.equals(s.id(), server.id)) {
                own = !running.get(i).equals(s.start());
            } else {
                others.add(running.get(i));
            }
        }
        var fence = mainFence();
        var lock = others.isEmpty() ? ProgramLock.NONE
                : fence.withPrograms(lockFor(others, host, fence::mayLock)).programs();
        if (!own) return new OwnStart(lock, Map.of(), List.of());
        var folder = ownRoot.resolve(String.valueOf(server.id));
        try {
            // A link at either name would carry the server's runner files to a folder a process behind the fence writes.
            for (var name : List.of(ownRoot, folder)) {
                if (Files.isSymbolicLink(name)) Files.delete(name);
            }
            Files.createDirectories(folder);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return new OwnStart(lock, ownRunnerFiles(folder), List.of(folder));
    }

    /**
     * The starts as they run: each server behind the fence whose npm or uv runner would write a cache, or uv's tools or
     * Pythons, where another loosened server's start runs from gets runner files of its own under {@code ownRoot}, in a
     * folder named for its id, as the Main Agent's commands do while such files are locked. Public so a test can pin it.
     */
    public static List<Start> asTheyRun(List<Loosened> servers, Host host, Path ownRoot) {
        var running = new ArrayList<Start>();
        for (var server : servers) {
            running.add(sharesRunnerFiles(server, servers, host)
                    ? withRunnerFiles(server, ownRunnerFiles(ownRoot.resolve(String.valueOf(server.id())))) : server.start());
        }
        return running;
    }

    /**
     * Refuses loosened {@code server}'s start, as {@code start} runs it, where {@link #startRefusal} does on Linux. On
     * macOS Seatbelt refuses a write to a locked link and the making of a locked missing file, so nothing is refused.
     *
     * @throws IllegalStateException naming why, which reaches the operator as the server's connection error
     */
    public static void requireStartable(McpServer server, Start start) {
        if (!LINUX) return;
        var refusal = startRefusal(server.name, start, recorded(server.savedProjectFiles), Host.current(),
                mainFence()::mayLock);
        if (refusal != null) throw new IllegalStateException(refusal);
    }

    /**
     * Why loosened server {@code name} does not start as {@code start} on Linux, or null where it may: there a mount
     * neither holds a link in place nor keeps a missing file from being made, so the operator's ruling (JF-797,
     * 2026-12-08) refuses the start where what it runs goes through a link in a folder a fenced process could write, until
     * the server's settings, or the {@code #!} line that names the link, name the real path, and where one of npm's or
     * uv's project files, or npm's global program for the package, was made after the operator's save recorded each there
     * by its {@link #identity} ({@code saved}, null where there is no record, which is refused too where the start looks
     * for any), until the operator saves the server again. A link in a folder of JClaw's user's own counts at any mode,
     * since a command could have pointed it elsewhere and then made the folder read-only (JF-829). Only a path
     * {@code mayLock} keeps counts, as the fence locks only those. Public so a test can pin it on any host.
     */
    public static @Nullable String startRefusal(String name, Start start, @Nullable Map<String, String> saved, Host host,
                                                Predicate<Path> mayLock) {
        var collector = new Collector(host);
        collector.add(start);
        var lock = collector.build(mayLock);
        // Checked first: the save that clears a link's refusal records the project files, so one made since is
        // named before any save can take it in unseen.
        var recordRefusal = recordRefusal(name, collector, lock, saved);
        if (recordRefusal != null) return recordRefusal;
        var links = lock.locked().stream()
                .filter(l -> l.shape() == Shape.LINK && l.path().getParent() != null
                        && HarnessSandbox.couldWrite(l.path().getParent(), host.uid()))
                .map(LockedPath::path).toList();
        if (links.isEmpty()) return null;
        var venvPython = collector.runs.stream().flatMap(LoosenedServerPrograms::filesFound)
                .filter(file -> Files.isSymbolicLink(file) && Files.exists(file.resolveSibling("../pyvenv.cfg")))
                .filter(file -> links.stream().anyMatch(link -> SandboxHiddenRoots.canonical(file)
                        .startsWith(SandboxHiddenRoots.canonical(link))))
                .map(file -> (" For this Python virtual environment, put a copy of %s in place of %s: Python run by its real"
                        + " path does not find the environment's packages.").formatted(SandboxHiddenRoots.canonical(file), file))
                .findFirst().orElse("");
        return ("MCP server '%s' is not started: what it starts goes through a link the Main Agent's commands could"
                + " replace, and on Linux the fence cannot hold a link in place: %s. Name the real path in the server's"
                + " command, arguments or environment, or on the #! line of a script it starts through, instead, or put"
                + " what the link leads to in place of the link.%s")
                .formatted(name, links.stream().map(link -> "%s leads to %s".formatted(link, SandboxHiddenRoots.canonical(link)))
                                .collect(Collectors.joining("; ")), venvPython);
    }

    private static @Nullable String recordRefusal(String name, Collector collector, ProgramLock lock,
                                                  @Nullable Map<String, String> saved) {
        var watched = watched(collector, lock);
        var found = found(watched);
        if (saved == null) {
            // A start that looks for no project file the fence keeps has none that could appear: nothing to record.
            if (watched.isEmpty()) return null;
            return ("MCP server '%s' is not started: JClaw has no record of the npm and uv project files where it starts,"
                    + " which it makes when the operator saves the server, and on Linux it starts a server with a loosened"
                    + " fence only against that record. %s").formatted(name, found.isEmpty() ? "Save the server again."
                    : "Check %s, then save the server again.".formatted(listed(List.copyOf(found.keySet()))));
        }
        var made = found.entrySet().stream().filter(e -> !e.getValue().equals(saved.get(e.getKey().toString())))
                .map(Map.Entry::getKey).toList();
        if (made.isEmpty()) return null;
        return ("MCP server '%s' is not started: %s %s made where it starts after the operator last saved it, which on"
                + " Linux the Main Agent's commands could have done. Check %s, then save the server again.")
                .formatted(name, listed(made), made.size() == 1 ? "was" : "were", made.size() == 1 ? "it" : "them");
    }

    /**
     * What the operator's save of {@code row} records for {@link #startRefusal}: the project files where its start looks
     * that are there now, as a JSON object of each path's {@link #identity}; null for a server whose start nothing
     * checks against one, so for every server on macOS, where Seatbelt holds these files.
     */
    public static @Nullable String recordFor(McpServer row) {
        if (!LINUX || row.transport != McpServer.Transport.STDIO || !McpServerFence.loosened(row)
                || JsonCredential.MCP_SERVER.unreadableReason(row.configJson) != null) {
            return null;
        }
        var server = configured(row);
        if (server == null) return null;
        var record = new JsonObject();
        projectFilesFound(server.start(), Host.current(), mainFence()::mayLock).forEach(record::addProperty);
        return record.toString();
    }

    /**
     * The paths a save of {@code record} would take in that the operator has not confirmed: each the {@code previous}
     * record lacks or holds as another entry, every one where there was none, less those the save names in
     * {@code accepted}.
     */
    public static List<String> unconfirmed(@Nullable String previous, @Nullable String record, Collection<String> accepted) {
        var now = recorded(record);
        if (now == null) return List.of();
        var before = Objects.requireNonNullElse(recorded(previous), Map.<String, String>of());
        return now.entrySet().stream().filter(e -> !e.getValue().equals(before.get(e.getKey()))
                && !accepted.contains(e.getKey())).map(Map.Entry::getKey).toList();
    }

    /** Why a save of server {@code name} that would take in {@code paths} unconfirmed is refused. */
    public static String unconfirmedRefusal(String name, List<String> paths) {
        return ("On Linux JClaw starts MCP server '%s' only with the npm and uv project files the operator has confirmed"
                + " where it starts, and these are new: %s. The Main Agent's commands could have made them. Check them,"
                + " then confirm to save.").formatted(name, listed(paths.stream().map(Path::of).toList()));
    }

    /**
     * The project files {@code start} looks for that are there now, of those the fence keeps ({@code mayLock}), each with
     * its {@link #identity}, which {@link #recordFor} records; public for a test.
     */
    public static Map<String, String> projectFilesFound(Start start, Host host, Predicate<Path> mayLock) {
        var collector = new Collector(host);
        collector.add(start);
        var found = new LinkedHashMap<String, String>();
        found(watched(collector, collector.build(mayLock))).forEach((path, identity) -> found.put(path.toString(), identity));
        return found;
    }

    /** The project files the start looks for that the lock keeps, there or not. */
    private static List<Path> watched(Collector collector, ProgramLock lock) {
        // One in a folder the lock binds read-only is no longer in it: no fenced process could make it there.
        var kept = lock.locked().stream().map(LockedPath::path).collect(Collectors.toUnmodifiableSet());
        return collector.projectFiles.stream().filter(kept::contains).toList();
    }

    private static Map<Path, String> found(List<Path> watched) {
        var found = new LinkedHashMap<Path, String>();
        for (var path : watched) {
            var identity = identity(path);
            if (identity != null) found.put(path, identity);
        }
        return found;
    }

    /**
     * What tells the entry at {@code path} from one made in its place, or null where none is there: its inode and its
     * birth time. Deleting it and making another there changes the birth time even where the new one gets the old inode,
     * as ext4 and overlayfs gave it, while a write to a file or a new entry in a folder changes neither (measured in the
     * dev image, 2026-12-08). Where the file system keeps no birth time the JDK gives the modified time instead, so there
     * such a write counts as a new entry too, and an entry remade on the old inode with the old modified time, which a
     * fenced command can set, passes: an accepted residual, as the process-sandboxing guide records.
     */
    private static @Nullable String identity(Path path) {
        try {
            var attributes = Files.readAttributes(path, "unix:ino,creationTime", LinkOption.NOFOLLOW_LINKS);
            return attributes.get("ino") + " " + attributes.get("creationTime");
        } catch (IOException _) {
            return null;
        }
    }

    /** The paths {@code json} records with their identities, or null where it holds no record of that shape. */
    private static @Nullable Map<String, String> recorded(@Nullable String json) {
        if (json == null) return null;
        var parsed = JsonParser.parseString(json);
        if (!parsed.isJsonObject()) return null;
        var record = new LinkedHashMap<String, String>();
        parsed.getAsJsonObject().entrySet().forEach(e -> record.put(e.getKey(), e.getValue().getAsString()));
        return record;
    }

    private static String listed(List<Path> paths) {
        var names = paths.stream().map(Path::toString).toList();
        return names.size() == 1 ? names.getFirst()
                : String.join(", ", names.subList(0, names.size() - 1)) + " and " + names.getLast();
    }

    private static Map<String, String> ownRunnerFiles(Path folder) {
        return Map.of("npm_config_cache", folder.resolve("npm").toString(), "UV_CACHE_DIR", folder.resolve("uv").toString(),
                "UV_TOOL_DIR", folder.resolve("uv-tools").toString(),
                "UV_PYTHON_INSTALL_DIR", folder.resolve("uv-python").toString());
    }

    private static boolean sharesRunnerFiles(Loosened server, List<Loosened> servers, Host host) {
        if (server.start().runUnfenced()) return false;
        var writes = runnerWrites(server.start(), host);
        if (writes.isEmpty()) return false;
        var others = servers.stream().filter(s -> s.id() != server.id()).map(Loosened::start).toList();
        return lockFor(others, host).locked().stream()
                .anyMatch(l -> writes.stream().anyMatch(w -> w.startsWith(l.path()) || l.path().startsWith(w)));
    }

    private static Start withRunnerFiles(Loosened server, Map<String, String> files) {
        var env = new LinkedHashMap<>(server.start().env());
        files.forEach((name, value) -> {
            if (!server.configured().contains(name)) env.put(name, value);
        });
        return new Start(server.start().command(), server.start().args(), env, server.start().runUnfenced());
    }

    private static Path ownRunnerRoot() {
        return WorkspaceFiles.mcpRunnerFilesRoot();
    }

    /**
     * Whether an agent tool refuses to write {@code target}: it is, or lies in, what a loosened server's start runs,
     * letter case ignored where the volume ignores it.
     */
    public static boolean refusesWrite(Path target) {
        return current().covers(SandboxHiddenRoots.canonical(target), MAC);
    }

    private static final String COMMAND_LINE_REFUSAL = "MCP server '%s' cannot run without the fence, read files in JClaw's"
            + " own folders or open apps while its command is a shell given a command line, as with -c: JClaw keeps what such"
            + " a server starts from changing, and cannot tell what that line starts. Make the server's command the program"
            + " the line runs, with its arguments.";

    private static final String SHELL_LINE_REFUSAL = "MCP server '%s' cannot run without the fence, read files in JClaw's"
            + " own folders or open apps while the #! line of %s gives a shell a command line, as with -c: JClaw keeps what"
            + " such a server starts from changing, and cannot tell what that line starts. Write the #! line to name the"
            + " program that command line starts, or make that program the server's command, with its arguments.";

    /**
     * Why {@code row}'s fence may not be loosened as it would start, or null where it may: its command, or what the
     * {@code #!} line of a script it starts through runs (JF-859), is a shell given a command line, and the lock reads the
     * shell as the program, not what the line runs, so the operator ruled that such a server is not loosened and is
     * pointed at the program directly (JF-799).
     */
    public static @Nullable String commandLineRefusal(McpServer row) {
        var server = configured(row);
        if (server == null) return null;
        var runs = runs(server.start(), Host.current());
        if (runs == null) return COMMAND_LINE_REFUSAL.formatted(row.name);
        var shell = commandLine(runs);
        if (shell == null) return null;
        var script = shell.script();
        return script == null ? COMMAND_LINE_REFUSAL.formatted(row.name) : SHELL_LINE_REFUSAL.formatted(row.name, script);
    }

    /**
     * Whether {@code start} runs a shell given a command line ({@link #SHELLS}, {@link #PWSH}), directly, through
     * {@code env} or by a script's {@code #!} line, the shell named as installed or by a link to it found where the start
     * would find it. Public so a test can pin it on any host.
     */
    public static boolean startsACommandLine(Start start, Host host) {
        var runs = runs(start, host);
        return runs == null || commandLine(runs) != null;
    }

    /** The first of {@code runs} that is a shell given a command line, or null. */
    private static @Nullable Run commandLine(Set<Run> runs) {
        return runs.stream().filter(LoosenedServerPrograms::isACommandLine).findFirst().orElse(null);
    }

    private static boolean isACommandLine(Run run) {
        var shell = nameOnAny(run, SHELL_NAMES);
        if (shell == null) return false;
        var syntax = SHELLS.get(shell);
        return syntax == null ? pwshGivenACommandLine(run.args()) : givenACommandLine(syntax, run.args());
    }

    /**
     * Why {@code row}'s fence may not be loosened as it would start, or null where it may: the lock would hold the program
     * a script's {@code #!} line has env start, and that line does not say for certain which it is, so the server is not
     * loosened, as one whose own env command line cannot be read is not ({@link #commandLineRefusal}, JF-859).
     */
    public static @Nullable String shebangRefusal(McpServer row) {
        var server = configured(row);
        var unread = server == null ? List.<Path>of() : unreadScripts(server.start(), Host.current());
        if (unread.isEmpty()) return null;
        return ("MCP server '%s' cannot run without the fence, read files in JClaw's own folders or open apps while"
                + " JClaw cannot tell which program the #! line of %s has env start: JClaw keeps what such a server starts"
                + " from changing. Make the server's command that program, with the script as its first argument, or write"
                + " the words after env's -S plainly, with no ${NAME}.").formatted(row.name, listed(unread));
    }

    /**
     * The scripts {@code start} runs, itself or as the interpreter another names, whose {@code #!} line is not read
     * exactly ({@link Shebang#exact}), each by its canonical path. Public so a test can pin it on any host.
     */
    public static List<Path> unreadScripts(Start start, Host host) {
        return List.copyOf(followed(start, host).unreadScripts);
    }

    /**
     * A program as a start runs it.
     *
     * @param words      its name and its arguments; none where an env in front of it is given no program
     * @param paths      each {@code PATH} it may be looked up on, one at a time
     * @param inherited  each {@code PATH} what it starts may be looked up on: not env's {@code -P} folders, which find
     *                   env's program and leave {@code PATH} as it is (measured on macOS 27.3), nor JClaw's own, which the
     *                   JDK alone searches, for the command of a server run unfenced
     * @param folder     the folder it runs in
     * @param throughEnv whether an env stands in front of it
     * @param script     the script whose {@code #!} line runs it, or null for the start's own command
     */
    private record Run(List<String> words, Map<String, String> env, List<String> paths, List<String> inherited, Path folder,
            boolean throughEnv, @Nullable Path script) {
        String program() {
            return words.getFirst();
        }

        List<String> args() {
            return words.subList(1, words.size());
        }

        /** {@code program}, given no arguments, as this one starts it. */
        Run running(String program) {
            return new Run(List.of(program), env, inherited, inherited, folder, throughEnv, script);
        }
    }

    /**
     * What {@code start} runs, as the lock follows it ({@link Collector#runs}); null where an env in front of its command
     * cannot be read exactly.
     */
    private static @Nullable Set<Run> runs(Start start, Host host) {
        var collector = followed(start, host);
        return collector.unreadCommand ? null : collector.runs;
    }

    private static Collector followed(Start start, Host host) {
        var collector = new Collector(host);
        collector.add(start);
        return collector;
    }

    private static final String UV_PYTHON_REFUSAL = "MCP server '%s' cannot run without the fence, read files in JClaw's"
            + " own folders or open apps while uv picks the Python it runs: JClaw keeps what such a server starts from"
            + " changing, and cannot tell which Python uv will find. Name the Python interpreter by its full path with"
            + " --python, before the program uv runs.";

    private static final String UV_OPTION_REFUSAL = "MCP server '%s' cannot run without the fence, read files in JClaw's"
            + " own folders or open apps while uv takes an option JClaw does not know, %s: JClaw keeps what such a server"
            + " starts from changing, and cannot tell which Python uv will run. Name the Python interpreter by its full"
            + " path with --python, ahead of that option.";

    private static final String UV_LINE_REFUSAL = "MCP server '%s' cannot run without the fence, read files in JClaw's own"
            + " folders or open apps while uv picks the Python the #! line of %s has it run: JClaw keeps what such a server"
            + " starts from changing, and cannot tell which Python uv will find. Name the Python interpreter by its full"
            + " path with --python on that line, as in uv run --python /full/path/to/python3 --script.";

    private static final String UV_LINE_OPTION_REFUSAL = "MCP server '%s' cannot run without the fence, read files in"
            + " JClaw's own folders or open apps while the #! line of %s gives uv an option JClaw does not know, %s: JClaw"
            + " keeps what such a server starts from changing, and cannot tell which Python uv will run. Name the Python"
            + " interpreter by its full path with --python on that line, ahead of that option.";

    /**
     * Why {@code row}'s fence may not be loosened as it would start, or null where it may: it is a uv run
     * ({@link #uvPython}), or starts through a script whose {@code #!} line is one (JF-859), and no absolute path names its
     * Python, which uv would otherwise find on {@code PATH}, among the versioned names in each folder, or in its own data,
     * where the Main Agent's commands could put one of their own; so the operator ruled that such a server is not loosened
     * (JF-799).
     */
    public static @Nullable String uvPythonRefusal(McpServer row) {
        var server = configured(row);
        var uv = server == null ? null : uvRun(server.start(), Host.current());
        if (uv == null || uv.python().path() != null) return null;
        var unknown = uv.python().unknownOption();
        var script = uv.script();
        if (script == null) {
            return unknown == null ? UV_PYTHON_REFUSAL.formatted(row.name) : UV_OPTION_REFUSAL.formatted(row.name, unknown);
        }
        return unknown == null ? UV_LINE_REFUSAL.formatted(row.name, script)
                : UV_LINE_OPTION_REFUSAL.formatted(row.name, script, unknown);
    }

    /**
     * A uv run's Python: the absolute path that names it, or null where uv picks it; and, where no path was read, the
     * option of uv's ahead of where it would be named that this does not know, past which uv's own options cannot be
     * told from its program's.
     */
    public record UvPython(@Nullable String path, @Nullable String unknownOption) {}

    /**
     * The Python {@code start} runs with where it is a uv run, uvx, {@code uv tool run} or {@code uv run}, found as
     * {@link #startsACommandLine} finds a shell, env and {@code #!} lines included, the first whose Python no absolute path
     * names where it runs more than one; null where it is none, or where env's words cannot be read, which that refuses.
     * Public so a test can pin it on any host.
     */
    public static @Nullable UvPython uvPython(Start start, Host host) {
        var uv = uvRun(start, host);
        return uv == null ? null : uv.python();
    }

    /** A uv run's Python, and the script whose {@code #!} line is that run, or null for the start's own command. */
    private record UvRun(UvPython python, @Nullable Path script) {}

    private static @Nullable UvRun uvRun(Start start, Host host) {
        var runs = runs(start, host);
        if (runs == null) return null;
        var uvRuns = runs.stream().flatMap(run -> Stream.ofNullable(uvPython(run)).map(python -> new UvRun(python, run.script())))
                .toList();
        return uvRuns.stream().filter(uv -> uv.python().path() == null).findFirst()
                .orElseGet(() -> uvRuns.isEmpty() ? null : uvRuns.getFirst());
    }

    /**
     * {@code run}'s Python where it is a uv run, else null. uv's options are read as the clap of uv 0.9.9 and 0.13.7
     * read them, up to the program uv runs, which takes every word after it: the first {@code --python} or {@code -p}
     * counts, since both refused a second, and outweighs {@code UV_PYTHON}, as uv 0.9.9 ranked them. {@code UV_PYTHON}
     * counts only where no env stands in front, whose assignments, {@code -u} and {@code -i} may change it.
     */
    private static @Nullable UvPython uvPython(Run run) {
        var runner = uvRunner(run);
        return runner == null ? null : uvPython(run, runner);
    }

    private static @Nullable UvPython uvPython(Run run, String runner) {
        var settingPython = run.throughEnv() ? null : setting(run.env(), "UV_PYTHON");
        return uvPythonIn(run.words(), "uvx".equals(runner) ? UvStage.RUN : UvStage.UV, settingPython);
    }

    /** How far uv's words have named the subcommand that runs a program: uv alone, {@code uv tool}, or a run. */
    private enum UvStage { UV, TOOL, RUN }

    /**
     * The Python uv's {@code words} name ahead of the program uv runs, as {@link #uvPython(Run)} reads them from stage
     * {@code first} on; where no option names one, {@code settingPython} where it is an absolute path; null where they
     * name no run.
     */
    private static @Nullable UvPython uvPythonIn(List<String> words, UvStage first, @Nullable String settingPython) {
        var stage = first;
        var i = 1;
        while (i < words.size()) {
            var word = words.get(i++);
            if (!word.startsWith("-") || "-".equals(word) || "--".equals(word)) {
                if (stage == UvStage.RUN) break;
                var next = uvSubcommand(stage, word);
                if (next == null) return null;
                stage = next;
                continue;
            }
            var option = uvOption(word);
            if (option.kind() == UvOption.Kind.SWITCH) continue;
            if (option.kind() == UvOption.Kind.UNKNOWN) return new UvPython(null, option.name());
            var value = option.value();
            if (value == null) value = i < words.size() ? words.get(i++) : "";
            if ("--python".equals(option.name()) || "-p".equals(option.name())) {
                return new UvPython(absolute(value), null);
            }
        }
        if (stage != UvStage.RUN) return null;
        return new UvPython(absolute(settingPython), null);
    }

    /** The stage after {@code word}, a word of uv's ahead of the run that is no option: null where it names no run. */
    private static @Nullable UvStage uvSubcommand(UvStage stage, String word) {
        if (stage == UvStage.UV && "tool".equals(word)) return UvStage.TOOL;
        if ("run".equals(word) || (stage == UvStage.TOOL && "uvx".equals(word))) return UvStage.RUN;
        return null;
    }

    /**
     * One option word of uv's as clap read it: a cluster of switches, an option this does not know, or one that takes a
     * value, with the value where the word holds it.
     */
    private record UvOption(Kind kind, String name, @Nullable String value) {
        enum Kind { SWITCH, UNKNOWN, VALUE }
    }

    /** {@code word}, an option word of uv's: a long {@code --x[=v]} or a cluster of letters. */
    private static UvOption uvOption(String word) {
        if (word.startsWith("--")) {
            var equals = word.indexOf('=');
            var option = equals < 0 ? word : word.substring(0, equals);
            if (UV_SWITCHES.contains(option)) return new UvOption(UvOption.Kind.SWITCH, option, null);
            if (!UV_VALUE_OPTIONS.contains(option)) return new UvOption(UvOption.Kind.UNKNOWN, option, null);
            return new UvOption(UvOption.Kind.VALUE, option, equals < 0 ? null : word.substring(equals + 1));
        }
        var k = 1;
        while (k < word.length() && UV_SWITCH_LETTERS.indexOf(word.charAt(k)) >= 0) k++;
        if (k == word.length()) return new UvOption(UvOption.Kind.SWITCH, word, null);
        var option = "-" + word.charAt(k);
        if (UV_VALUE_LETTERS.indexOf(word.charAt(k)) < 0) return new UvOption(UvOption.Kind.UNKNOWN, option, null);
        // clap took -p=X as X.
        var rest = word.substring(k + 1);
        if (rest.isEmpty()) return new UvOption(UvOption.Kind.VALUE, option, null);
        return new UvOption(UvOption.Kind.VALUE, option, rest.substring(rest.startsWith("=") ? 1 : 0));
    }

    private static @Nullable String absolute(@Nullable String path) {
        return path != null && path.startsWith("/") ? path : null;
    }

    private static @Nullable String uvRunner(Run run) {
        return runner(run, UV_RUNNERS);
    }

    /**
     * Which of {@code runners} {@code run} starts: the one its name leads to on any of its PATHs, since uv 0.9.9's uv run
     * through a link named uvx acted as uv, and npm 12.2.1's npx through one named npm as npx; else the one it is called
     * by, which a shim such as mise's dispatches on.
     */
    private static @Nullable String runner(Run run, Map<String, String> runners) {
        return namesLedTo(run).flatMap(name -> Stream.ofNullable(runners.get(name))).findFirst()
                .orElseGet(() -> runners.get(baseName(run.program())));
    }

    /** The one of {@code names} that names {@code run}'s program, or the file it leads to on any of its PATHs; or null. */
    private static @Nullable String nameOnAny(Run run, Set<String> names) {
        var given = baseName(run.program());
        return names.contains(given) ? given : namesLedTo(run).filter(names::contains).findFirst().orElse(null);
    }

    /** The name of the file {@code run}'s program leads to on each of its PATHs, searched alone, as env may. */
    private static Stream<String> namesLedTo(Run run) {
        return filesLedTo(run).map(Path::getFileName).filter(Objects::nonNull).map(Path::toString);
    }

    private static Stream<Path> filesLedTo(Run run) {
        return filesFound(run).map(SandboxHiddenRoots::canonical);
    }

    /** {@code run}'s program as each of its PATHs, searched alone, finds it. */
    private static Stream<Path> filesFound(Run run) {
        return run.paths().stream().map(path -> found(run.program(), List.of(path), run.folder())).filter(Objects::nonNull);
    }

    /** {@code name} as execvp finds it from {@code folder}: a path as given, or the first program on {@code paths}. */
    private static @Nullable Path found(String name, List<String> paths, Path folder) {
        if (name.contains("/")) return pathOf(name, folder);
        return paths.stream().flatMap(path -> Arrays.stream(path.split(":", -1)))
                .map(dir -> dir.isEmpty() ? folder : pathOf(dir, folder)).filter(Objects::nonNull).map(dir -> dir.resolve(name))
                .filter(file -> Files.isRegularFile(file) && Files.isExecutable(file)).findFirst().orElse(null);
    }

    private static @Nullable Path pathOf(String value, Path base) {
        try {
            var path = Path.of(value);
            return (path.isAbsolute() ? path : base.resolve(path)).normalize();
        } catch (InvalidPathException _) {
            return null;
        }
    }

    /**
     * What env runs, as {@link EnvReader} read it.
     *
     * @param words     its program and that program's arguments, none if it runs none
     * @param env       the environment it gives the program
     * @param path      the {@code PATH} it searches for the program, or null where its words give none; in this and in
     *                  {@code inherited} a {@code $} env expands stands after {@link SplitString#EXPANDED}
     * @param inherited the {@code PATH} it leaves the program to search, or null where its words leave its own
     * @param folder    the folder it runs the program in, or null where its words give none
     * @param exact     whether its words were read exactly
     */
    public record EnvRun(List<String> words, Map<String, String> env, @Nullable String path, @Nullable String inherited,
            @Nullable String folder, boolean exact) {
        /** The folder the program runs in where env itself runs in {@code base}. */
        Path folderFrom(Path base) {
            var named = folder == null ? null : pathOf(folder, base);
            return named == null ? base : named;
        }
    }

    /**
     * One of env's options: the letter it stands for, 0 where it changes nothing read here, and the value its own word
     * holds.
     */
    private record EnvOption(char letter, @Nullable String attached) {
        static final EnvOption NONE = new EnvOption((char) 0, null);
    }

    /**
     * Reads env's words, a command line's and a {@code #!} line's alike, past its own options and assignments to what it
     * runs. Options are read as getopt reads them, a value letter taking the rest of its cluster or the next word, and a
     * long option shortened while unique. env looks its program up on {@code -P}'s folders, else on a {@code PATH=} it
     * sets, else with execvp's default once {@code -i} or {@code -u PATH} leaves none (measured with macOS 27.3's env,
     * GNU's 9.7 and uutils 0.10.0's).
     *
     * <p>Not read exactly, since those three part there: a {@code -S} string {@link SplitString} cannot split; one inside
     * another, or that uutils' env leaves unsplit or alone splits ({@link #ENV_SPLIT_WORDS}); an option word after an
     * assignment or a lone {@code -}, and a lone {@code -} after {@code --}, each an option to one and the program to
     * another; an option none of them has; and {@code -f}, whose file may set {@code PATH}. The words are then read on as
     * they stand: a server whose command or script's line is read so is not loosened, and what the words name is still
     * locked, for a server that starts from it already. macOS's env has no long option, and refuses each read here but {@code --unset}, after which
     * it runs the next word with no environment.
     */
    private static final class EnvReader {
        private final List<String> rest;
        private final Map<String, String> env;
        /** Whether uutils' env may read these words, which alone splits a {@code -S} word past the program. */
        private final boolean mayBeUutils;
        /** The last {@code PATH} set, or execvp's default where it was last cleared. */
        private @Nullable String inherited;
        private @Nullable String programFolders;
        private @Nullable String folder;
        private boolean split;
        /** Where in {@link #rest} the last {@code -S} string's words end. */
        private int splitEnd;
        private boolean exact = true;

        /**
         * @param words env's own name, then the words it is given
         * @param env   the environment it is started with
         */
        EnvReader(List<String> words, Map<String, String> env, boolean mayBeUutils) {
            rest = new ArrayList<>(words.subList(1, words.size()));
            this.env = new LinkedHashMap<>(env);
            this.mayBeUutils = mayBeUutils;
        }

        EnvRun read() {
            var optionsEnd = -1;
            // Past an assignment or a lone -, a word starting with - is the program to one env and an option to another.
            var dashesPart = false;
            var i = 0;
            while (i < rest.size()) {
                var word = rest.get(i);
                if (dashesPart && word.startsWith("-")) exact = false;
                if ("-".equals(word)) {
                    if (optionsEnd >= 0) exact = false;
                    clear();
                    dashesPart = true;
                    i++;
                } else if (optionsEnd < 0 && "--".equals(word)) {
                    optionsEnd = i++;
                } else if (optionsEnd < 0 && word.startsWith("-")) {
                    i += option(i);
                } else if (word.contains("=")) {
                    assign(word);
                    dashesPart = true;
                    i++;
                } else {
                    break;
                }
            }
            if (optionsEnd < 0) optionsEnd = i;
            if (optionsEnd < splitEnd && mayBeUutils && rest.stream().skip(splitEnd).anyMatch(EnvReader::splits)) {
                exact = false;
            }
            return new EnvRun(rest.stream().skip(i).map(EnvReader::asWritten).toList(), env, programFolders == null ? inherited : programFolders,
                    inherited, folder, exact);
        }

        /** {@code word} without the marks {@link SplitString} leaves in it. */
        static String asWritten(String word) {
            return word.replace(SplitString.EXPANDED, "");
        }

        /** Whether {@code word} gives {@code -S} its string as every env that has the option reads it. */
        private static boolean splits(String word) {
            return ENV_SPLIT_WORDS.stream().anyMatch(word::startsWith);
        }

        private void clear() {
            env.clear();
            inherited = EXECVP_DEFAULT_PATH;
        }

        private void unset(String name) {
            env.remove(name);
            if ("PATH".equals(name)) inherited = EXECVP_DEFAULT_PATH;
        }

        private void assign(String word) {
            var equals = word.indexOf('=');
            var value = word.substring(equals + 1);
            env.put(asWritten(word.substring(0, equals)), asWritten(value));
            if (word.startsWith("PATH=")) inherited = value;
        }

        /**
         * Reads the option word at {@code i} and the value it takes: returns how many words it took, none where a
         * {@code -S} string's words took their place in {@link #rest}, to be read next.
         */
        private int option(int i) {
            var word = rest.get(i);
            var option = word.startsWith("--") ? longOption(word) : cluster(word);
            var letter = option.letter();
            if (letter == 'i') clear();
            if (ENV_VALUE_LETTERS.indexOf(letter) < 0) return 1;
            var value = option.attached();
            var taken = value == null && i + 1 < rest.size() ? 2 : 1;
            if (value == null) value = taken == 2 ? rest.get(i + 1) : "";
            if (letter == 'S') {
                if (!splits(word)) exact = false;
                split(i, i + taken, value);
                return 0;
            }
            if (taken == 2 && splits(value)) exact = false;
            switch (letter) {
                case 'P' -> programFolders = value;
                case 'C' -> folder = asWritten(value);
                case 'f' -> exact = false;
                case 'u' -> unset(value);
                default -> { }
            }
            return taken;
        }

        private void split(int from, int to, String value) {
            var string = new SplitString(value);
            exact &= string.exact && !split;
            split = true;
            rest.subList(from, to).clear();
            rest.addAll(from, string.words);
            splitEnd = from + string.words.size();
        }

        private EnvOption longOption(String word) {
            if (word.length() > ENV_SPLIT_STRING.length() && word.startsWith(ENV_SPLIT_STRING)) {
                // uutils 0.10.0 splits whatever follows the name, which Linux hands env with the name in one word.
                var string = word.substring(ENV_SPLIT_STRING.length());
                return new EnvOption('S', string.startsWith("=") ? string.substring(1) : string);
            }
            var equals = word.indexOf('=');
            var name = word.substring(2, equals < 0 ? word.length() : equals);
            var named = ENV_LONG_OPTIONS.stream().filter(o -> !name.isEmpty() && o.getKey().startsWith(name)).toList();
            if (named.size() != 1) exact = false;
            if (named.isEmpty()) return EnvOption.NONE;
            return new EnvOption(named.getFirst().getValue(), equals < 0 ? null : word.substring(equals + 1));
        }

        /**
         * The option cluster {@code word}, read to its first value letter, which takes the rest of the cluster; each
         * {@code -i} ahead of that clears the environment.
         */
        private EnvOption cluster(String word) {
            for (int k = 1; k < word.length(); k++) {
                var c = word.charAt(k);
                if (ENV_VALUE_LETTERS.indexOf(c) >= 0) {
                    return new EnvOption(c, k + 1 < word.length() ? word.substring(k + 1) : null);
                }
                if (c == 'i') clear();
                if (ENV_SWITCH_LETTERS.indexOf(c) < 0) exact = false;
            }
            return EnvOption.NONE;
        }
    }

    /**
     * env's {@code -S} string as words. macOS 27.3's env, GNU's 9.7 and uutils 0.10.0's split 12,000 random strings of
     * quotes, escapes, comments and blanks alike wherever each took one, but for a backslash ahead of a blank and for a
     * comment, which uutils' ends at a newline and the others at the string's end. Not {@link #exact} where the string
     * holds either, an escape or a {@code $} env refuses, a quote left open, or a variable, whose value comes from JClaw's
     * own environment beneath the server's and from env's assignments, {@code -u} and {@code -i}, which macOS 27.2's env
     * and uutils 0.10.0's apply in a different order; {@link #words} then holds each as it is written, a variable's
     * {@code $} after {@link #EXPANDED}.
     */
    private static final class SplitString {
        /** Ahead of a {@code $} that env expands, where any other names itself: no word a process is given can hold it. */
        static final String EXPANDED = "\0";

        private final String value;
        private final List<String> words = new ArrayList<>();
        private @Nullable StringBuilder word;
        /** The quote being read, or 0 outside one. */
        private char quote;
        private boolean exact = true;

        SplitString(String value) {
            this.value = value;
            var i = 0;
            while (i < value.length()) i = value.charAt(i) == '\\' ? escape(i + 1) : plain(i);
            if (quote != 0) exact = false;
            endWord();
        }

        /** Reads the character at {@code i}, no backslash: returns where to read on. */
        private int plain(int i) {
            var c = value.charAt(i);
            if (quote == 0 && SPLIT_BLANKS.indexOf(c) >= 0) {
                endWord();
            } else if (quote == 0 && word == null && c == '#') {
                if (value.indexOf('\n', i) >= 0) exact = false;
                return value.length();
            } else if (c == quote) {
                quote = 0;
            } else if (quote == 0 && (c == '"' || c == '\'')) {
                quote = c;
                append("");
            } else {
                if (c == '$' && quote != '\'') {
                    exact = false;
                    append(EXPANDED);
                }
                append(String.valueOf(c));
            }
            return i + 1;
        }

        /** Reads what stands at {@code i}, after a backslash: returns where to read on. */
        private int escape(int i) {
            var c = i < value.length() ? value.charAt(i) : 0;
            if (quote == '\'' && c != '\'' && c != '\\') {
                append("\\");
                return i;
            }
            if (quote == 0 && c == 'c') return value.length();
            var known = SPLIT_ESCAPES.indexOf(c);
            if (quote == 0 && c == '_') {
                endWord();
            } else if (known >= 0) {
                append(SPLIT_ESCAPED.substring(known, known + 1));
            } else {
                exact = false;
                return i;
            }
            return i + 1;
        }

        private void append(String text) {
            if (word == null) word = new StringBuilder();
            word.append(text);
        }

        private void endWord() {
            if (word != null) words.add(word.toString());
            word = null;
        }
    }

    private static Map<String, ShellSyntax> shells() {
        var shells = new LinkedHashMap<String, ShellSyntax>();
        shells.putAll(allWith(POSIX_SHELL, "sh", "bash", "rbash", "dash", "ash", "hush", "bosh", "zsh", "rzsh", "pdksh",
                "oksh", "loksh", "yash", "posh"));
        var ksh = new ShellSyntax("c", "oOR", List.of(), POSIX_SHELL.valueLong(), true);
        shells.putAll(allWith(ksh, "ksh", "ksh93", "rksh"));
        var mksh = new ShellSyntax("c", "oOT", List.of(), List.of(), true);
        shells.put("mksh", mksh);
        shells.put("lksh", mksh);
        var csh = new ShellSyntax("c", "", List.of(), List.of(), true);
        shells.put("csh", csh);
        shells.put("tcsh", csh);
        shells.put("fish", new ShellSyntax("cC", "pdfDo", List.of("command", "init-command"),
                List.of("debug", "debug-output", "debug-stack-frames", "features", "profile", "profile-startup"), true));
        shells.put("nu", new ShellSyntax("ce", "", List.of("commands", "execute"), List.of(), false));
        var unread = new ShellSyntax("c", "", List.of("command"), List.of(), false);
        shells.putAll(allWith(unread, "elvish", "xonsh", "osh", "ysh", "rc", "es"));
        return Map.copyOf(shells);
    }

    private static Map<String, ShellSyntax> allWith(ShellSyntax syntax, String... names) {
        return Arrays.stream(names).collect(Collectors.toUnmodifiableMap(Function.identity(), _ -> syntax));
    }

    /**
     * Whether a shell's {@code args} give it a command line, as its {@code syntax} reads them: ahead of a {@code --} or
     * {@code -}, and ahead of its script where that ends its options.
     */
    private static boolean givenACommandLine(ShellSyntax syntax, List<String> args) {
        // found[i]: whether reading from args[i] finds one; filled from the end, as a cluster's value letters may take
        // the next words or not, and both readings go on from there.
        var found = new boolean[args.size() + 1];
        for (int i = args.size() - 1; i >= 0; i--) found[i] = commandLineAt(syntax, args, i, found);
        return found[0];
    }

    private static boolean commandLineAt(ShellSyntax syntax, List<String> args, int i, boolean[] found) {
        var arg = args.get(i);
        var end = args.size();
        if ("--".equals(arg) || "-".equals(arg)) return false;
        if (arg.startsWith("--")) return longCommandLineAt(syntax, arg, i, end, found);
        if (arg.length() > 1 && (arg.startsWith("-") || arg.startsWith("+"))) {
            return clusterCommandLineAt(syntax, arg, i, end, found);
        }
        return !syntax.optionsEndAtScript() && found[i + 1];
    }

    /** {@link #commandLineAt} where {@code arg}, the word at {@code i}, is a long option. */
    private static boolean longCommandLineAt(ShellSyntax syntax, String arg, int i, int end, boolean[] found) {
        var equals = arg.indexOf('=');
        var name = arg.substring(2, equals < 0 ? arg.length() : equals);
        if (startsAny(syntax.commandLong(), name)) return true;
        return found[Math.min(i + (equals < 0 && startsAny(syntax.valueLong(), name) ? 2 : 1), end)];
    }

    /** {@link #commandLineAt} where {@code arg}, the word at {@code i}, is an option cluster. */
    private static boolean clusterCommandLineAt(ShellSyntax syntax, String arg, int i, int end, boolean[] found) {
        var nextWords = 0;
        var firstValueEndsCluster = -1;
        // Every letter, a value's included: fish takes -cecho as the command line echo.
        for (int k = 1; k < arg.length(); k++) {
            var letter = arg.charAt(k);
            if (arg.startsWith("-") && syntax.commandLetters().indexOf(letter) >= 0) return true;
            if (syntax.valueLetters().indexOf(letter) >= 0) {
                nextWords++;
                if (firstValueEndsCluster < 0) firstValueEndsCluster = k == arg.length() - 1 ? 1 : 0;
            }
        }
        return found[Math.min(i + 1 + nextWords, end)] || found[Math.min(i + 1 + Math.max(firstValueEndsCluster, 0), end)];
    }

    /**
     * Whether pwsh's {@code args} give it a command line ahead of its script, which {@code -File} or its first word
     * with no dash names, and after which every word is the script's.
     */
    private static boolean pwshGivenACommandLine(List<String> args) {
        var i = 0;
        while (i < args.size()) {
            var arg = args.get(i);
            if (!arg.startsWith("-")) return false;
            var name = arg.substring(arg.startsWith("--") ? 2 : 1).toLowerCase(Locale.ROOT);
            if (startsAny(PWSH_COMMAND, name)) return true;
            if (name.isEmpty() || "file".startsWith(name)) return false;
            if (name.length() >= 2 && startsAny(PWSH_VALUE, name) || PWSH_VALUE_SHORT.contains(name)) i++;
            i++;
        }
        return false;
    }

    /** Whether {@code name} is one of {@code names} or the start of one. */
    private static boolean startsAny(List<String> names, String name) {
        return !name.isEmpty() && names.stream().anyMatch(n -> n.startsWith(name));
    }

    /** Whether an agent tool refuses to replace {@code folder} whole: it is, lies in or holds a locked path. */
    public static boolean refusesReplacing(Path folder) {
        return current().reaches(SandboxHiddenRoots.canonical(folder), MAC);
    }

    private static HarnessSandbox.MainFence mainFence() {
        return HarnessSandbox.MainFence.current(WorkspaceFiles.workspaceRoot().toFile());
    }

    private static List<Loosened> loosened() {
        List<McpServer> rows = McpServer.find("transport = ?1", McpServer.Transport.STDIO).fetch();
        var servers = new ArrayList<Loosened>();
        for (var row : rows) {
            if (!McpServerFence.loosened(row) || JsonCredential.MCP_SERVER.unreadableReason(row.configJson) != null) continue;
            var server = configured(row);
            if (server != null) servers.add(server);
        }
        return servers;
    }

    /** {@code row}'s start as its readable settings make it, or null where they name no command. */
    private static @Nullable Loosened configured(McpServer row) {
        var cfg = McpServerService.explodeConfigJson(row.transport, row.configJson);
        var command = cfg.command();
        if (command == null || command.isBlank()) return null;
        var env = SubprocessEnv.filteredHostEnv();
        env.putAll(cfg.env());
        return new Loosened(row.id == null ? 0 : row.id, new Start(command, cfg.args(), env, row.runUnfenced),
                Set.copyOf(cfg.env().keySet()));
    }

    /** The lock for {@code starts} on {@code host}, before a fence keeps what it may; public so a test can pin it. */
    public static ProgramLock lockFor(List<Start> starts, Host host) {
        return lockFor(starts, host, _ -> true);
    }

    /**
     * {@link #lockFor(List, Host)} keeping only the paths {@code mayLock} lets a fence lock ({@link
     * HarnessSandbox.MainFence#mayLock}), before a path in a locked folder is left to that folder's lock: a program's
     * installation folder that holds JClaw's own folder is one the fence leaves unlocked, and the program in it must
     * not go with it.
     */
    public static ProgramLock lockFor(List<Start> starts, Host host, Predicate<Path> mayLock) {
        var collector = new Collector(host);
        for (var start : starts) collector.add(start);
        return collector.build(mayLock);
    }

    /** What {@code start}'s npm or uv runner writes as it starts that runner variables move: its caches and uv's data. */
    static List<Path> runnerWrites(Start start, Host host) {
        var collector = new Collector(host);
        collector.add(start);
        return List.copyOf(collector.writes);
    }

    private static final class Collector {
        private final Host host;
        private final Map<Path, Shape> locked = new LinkedHashMap<>();
        private final Set<Path> writes = new LinkedHashSet<>();
        /** Each path locked as {@link Shape#ABSENT} where it is missing, whether it is or not: what JF-797 records. */
        private final Set<Path> projectFiles = new LinkedHashSet<>();
        /**
         * Each link a lookup passes through in a folder no process of JClaw's user could write. Nothing replaces it in
         * place, but it moves with that folder, so the folders above it a process could rename are pinned (JF-797).
         */
        private final Set<Path> heldLinks = new LinkedHashSet<>();
        /**
         * Each program run, past each env in front of it: the start's own command first, then what the {@code #!} line of
         * each script run runs.
         */
        private final Set<Run> runs = new LinkedHashSet<>();
        /** Whether an env in front of the start's own command is not read exactly. */
        private boolean unreadCommand;
        /** Each script run whose {@code #!} line is not read exactly ({@link Shebang#exact}). */
        private final Set<Path> unreadScripts = new LinkedHashSet<>();
        private boolean ownCaches;

        Collector(Host host) {
            this.host = host;
        }

        void add(Start start) {
            follow(command(start, host), 0);
        }

        /** {@code start}'s command as it stands, an env in front of what it runs included. */
        private static Run command(Start start, Host host) {
            return new Run(Stream.concat(Stream.of(start.command()), start.args().stream()).toList(), start.env(),
                    searchPaths(start, host), List.of(serverPath(start)), host.workingFolder(), false, null);
        }

        /**
         * Where a start's command is looked up: the server's {@code PATH}, and for one run unfenced JClaw's own, which the
         * JDK searches for the command.
         */
        private static List<String> searchPaths(Start start, Host host) {
            var paths = new LinkedHashSet<String>();
            paths.add(serverPath(start));
            if (start.runUnfenced()) paths.add(host.jclawPath());
            return List.copyOf(paths);
        }

        private static String serverPath(Start start) {
            return start.env().getOrDefault("PATH", DEFAULT_PATH);
        }

        /**
         * Locks {@code run}'s program and what it reads and, while that is env, what env runs in its turn, its words as they
         * stand where they are not read exactly.
         */
        private void follow(Run run, int depth) {
            var at = run;
            for (var env = envRun(at); env != null; env = envRun(at)) {
                var script = at.script();
                if (script != null) {
                    // An env the line's own env runs (Shebang.exact), known here by a link too.
                    unreadScripts.add(script);
                } else if (!env.exact()) {
                    unreadCommand = true;
                }
                reads(at, program(at, depth), depth);
                at = pastEnv(env, env.words(), at, script);
            }
            if (at.words().isEmpty()) return;
            runs.add(at);
            reads(at, program(at, depth), depth);
        }

        /** What {@code run} has env run, where its program is env; else null. */
        private static @Nullable EnvRun envRun(Run run) {
            if (run.words().isEmpty() || nameOnAny(run, ENV_NAMES) == null) return null;
            return new EnvReader(run.words(), run.env(), true).read();
        }

        /**
         * What {@code run}'s program reads as it starts: each file its arguments name and, for npm's and uv's runners, their
         * own files and the Python a uv run names. {@code command} is the program found.
         */
        private void reads(Run run, @Nullable Path command, int depth) {
            var uv = uvRunner(run);
            var folders = new ArrayList<Path>();
            folders.add(run.folder());
            // uv runs in the folder --directory names; and since an option after the command it runs is that
            // command's, which this reading cannot tell apart, both folders count.
            if (uv != null) {
                folders.addAll(namedFolders(optionOrSetting(run, "--directory", "UV_WORKING_DIRECTORY"), run.folder()));
            }
            for (var arg : run.args()) fileArgument(arg, folders);
            var npm = npmRunner(run);
            if (npm != null) npmFiles(run, npm, command, folders);
            if (uv != null) {
                uvFiles(run, uv, folders, depth);
                namedPython(run, uv, depth);
            }
        }

        private static @Nullable String npmRunner(Run run) {
            return runner(run, NPM_RUNNERS);
        }

        /**
         * The Python {@code run}, of uv's program {@code runner}, names by its absolute path ({@link #uvPython}), locked as
         * the command is; for a folder, what uv 0.9.9 ran from it, its {@code bin/python3} or {@code bin/python}.
         */
        private void namedPython(Run run, String runner, int depth) {
            var named = uvPython(run, runner);
            var python = named == null ? null : named.path();
            if (python == null) return;
            program(run.running(python), depth);
            var folder = pathOf(python, run.folder());
            if (folder == null || !Files.isDirectory(folder)) return;
            for (var name : List.of("bin/python3", "bin/python")) {
                program(run.running(folder.resolve(name).toString()), depth);
            }
        }

        /**
         * {@code run}'s program as execvp finds it: a path as given, or the first executable file in a {@code PATH} folder;
         * returns what it leads to, or null where it is found nowhere.
         */
        private @Nullable Path program(Run run, int depth) {
            if (run.words().isEmpty() || run.program().isBlank() || depth > INTERPRETER_DEPTH) return null;
            var name = run.program();
            if (name.contains("/")) {
                var given = pathOf(name, run.folder());
                return given == null ? null : executable(given, name, run, depth);
            }
            return onPaths(name, run, depth);
        }

        /** What {@code name}, the program of {@code run}, leads to on its PATHs, or null where none of them holds it. */
        private @Nullable Path onPaths(String name, Run run, int depth) {
            Path found = null;
            for (var pathEnv : run.paths()) {
                for (var dir : pathEnv.split(":", -1)) {
                    var folder = dir.isEmpty() ? run.folder() : pathOf(dir, run.folder());
                    if (folder == null) continue;
                    var candidate = folder.resolve(name);
                    if (Files.isRegularFile(candidate) && Files.isExecutable(candidate)) {
                        var real = executable(candidate, (dir.isEmpty() ? "." : dir) + "/" + name, run, depth);
                        if (found == null) found = real;
                        break;
                    }
                    // Ahead of the one found, or in every folder where none is: a program the command left here would
                    // come first.
                    linksOn(candidate, false, 0);
                    put(entry(candidate), Shape.MISSING_FILE);
                }
            }
            return found;
        }

        /** Locks {@code file}, {@code run}'s program, started by the name {@code called}, and what its {@code #!} line runs. */
        private Path executable(Path file, String called, Run run, int depth) {
            var real = linkAndTarget(file, Shape.MISSING_FILE);
            for (var part : installation(real)) put(part, Shape.MISSING_FOLDER);
            var shebang = shebang(real, run);
            if (shebang == null) return real;
            if (shebang.env() != null) program(run.running(shebang.interpreter()), depth + 1);
            if (!shebang.exact()) unreadScripts.add(real);
            if (!shebang.words().isEmpty()) follow(lineRun(shebang, called, real, run), depth + 1);
            return real;
        }

        /**
         * What {@code shebang}, the line of the script {@code real}, runs where {@code run} starts that script by the name
         * {@code called}: the line's words, then that name, as the kernel hands it on, so an interpreter {@code -C} has run
         * elsewhere reads a relative one there (measured on macOS 27.3 and Linux 7.0.14), then the script's own words.
         */
        private static Run lineRun(Shebang shebang, String called, Path real, Run run) {
            var words = Stream.of(shebang.words(), List.of(called), run.args()).flatMap(List::stream).toList();
            var env = shebang.env();
            if (env != null) return pastEnv(env, words, run, real);
            return new Run(words, run.env(), run.inherited(), run.inherited(), run.folder(), run.throughEnv(), real);
        }

        /**
         * {@code words}, what {@code env} runs where {@code run} starts it, found as env finds it: on the {@code PATH} its
         * own words set or {@code -P}'s folders, and from the folder they name.
         */
        private static Run pastEnv(EnvRun env, List<String> words, Run run, @Nullable Path script) {
            return new Run(words, env.env(), pathsFrom(env.path(), run), pathsFrom(env.inherited(), run),
                    env.folderFrom(run.folder()), true, script);
        }

        /**
         * Each {@code PATH} {@code own}, one the words of an env that {@code run} starts give, may be, a {@code $PATH} env
         * expands standing for each one that env may inherit; those where the words give none.
         */
        private static List<String> pathsFrom(@Nullable String own, Run run) {
            if (own == null) return run.inherited();
            if (!own.contains(SplitString.EXPANDED)) return List.of(own);
            return run.inherited().stream().map(p -> EnvReader.asWritten(own.replace(SplitString.EXPANDED + "${PATH}", p)
                    .replace(SplitString.EXPANDED + "$PATH", p))).distinct().toList();
        }

        /**
         * Where {@code real}'s installation keeps the rest of it, npm's package for {@code npx} or
         * {@code lib/node_modules} beside {@code node}: the folder above its {@code bin} folder, unless that holds many
         * programs', or for a conda environment that {@code bin} and {@code lib}.
         */
        private List<Path> installation(Path real) {
            var folder = real.getParent();
            if (folder == null || folder.getFileName() == null || !"bin".equals(folder.getFileName().toString())) {
                return List.of(real);
            }
            var prefix = folder.getParent();
            if (prefix == null || shared(prefix)) return List.of(real);
            if (Files.isDirectory(prefix.resolve(CONDA_META))) return List.of(folder, prefix.resolve("lib"));
            return List.of(prefix);
        }

        private boolean shared(Path prefix) {
            return SHARED_PREFIXES.contains(prefix.toString()) || host.home().startsWith(prefix)
                    || SHARED_IN_HOME.stream().anyMatch(name -> prefix.equals(host.home().resolve(name)));
        }

        /** {@code arg}, and the value of an {@code --option=value}, where it names a file, against each folder. */
        private void fileArgument(String arg, List<Path> folders) {
            var values = new ArrayList<>(List.of(arg));
            var equals = arg.indexOf('=');
            if (arg.startsWith("-") && equals > 0) values.add(arg.substring(equals + 1));
            for (var value : values) {
                if (value.isEmpty()) continue;
                for (var folder : folders) {
                    var path = pathOf(value, folder);
                    if (path != null && Files.isRegularFile(path)) linkAndTarget(path, Shape.MISSING_FILE);
                }
            }
        }

        /**
         * npm's cache and settings, those the server's arguments name as well as those its environment or npm's defaults
         * do, since an option after the package npx runs is the package's own; the global prefix's packages and settings,
         * and the program npx runs from its {@code bin} for the command, for each prefix npm may take; and its project
         * files in each folder it may start from and every one above ({@link #NPM_PROJECT_FILES}).
         */
        private void npmFiles(Run run, String runner, @Nullable Path command, List<Path> folders) {
            ownCaches = true;
            var env = run.env();
            var args = run.args();
            var base = run.folder();
            var caches = new ArrayList<>(pathsOf(options(args, "--cache"), base));
            caches.add(settingPath(run, host.home().resolve(".npm"), "npm_config_cache", "NPM_CONFIG_CACHE"));
            for (var cache : caches) {
                linkAndTarget(cache, Shape.MISSING_FOLDER);
                writes.add(cache);
            }
            var userConfigs = new ArrayList<>(pathsOf(options(args, "--userconfig"), base));
            userConfigs.add(settingPath(run, host.home().resolve(".npmrc"), "npm_config_userconfig", "NPM_CONFIG_USERCONFIG"));
            var configs = new ArrayList<>(userConfigs);
            configs.addAll(pathsOf(options(args, "--globalconfig"), base));
            var globalConfig = setting(env, "npm_config_globalconfig", "NPM_CONFIG_GLOBALCONFIG");
            if (globalConfig != null) configs.addAll(pathsOf(List.of(globalConfig), base));
            for (var config : configs) linkAndTarget(config, Shape.MISSING_FILE);

            var npxOwn = "npx".equals(runner) ? npxOwnArgs(args) : null;
            var cliPrefixes = namedFolders(options(npxOwn != null ? npxOwn : args, "--prefix", "-C"), base);
            var prefixes = new LinkedHashSet<>(cliPrefixes);
            for (var name : List.of("npm_config_prefix", "NPM_CONFIG_PREFIX", "PREFIX")) {
                var value = setting(env, name);
                if (value != null) prefixes.addAll(pathsOf(List.of(value), base));
            }
            // npm's own npmrc, beside its package.json, is where Homebrew's node names its prefix.
            if (command != null && command.getParent() != null && command.getParent().getParent() != null
                    && "bin".equals(String.valueOf(command.getParent().getFileName()))) {
                addPrefix(prefixes, command.getParent().getParent().resolve("npmrc"), base);
            }
            for (var config : userConfigs) addPrefix(prefixes, config, base);
            var node = found("node", run.inherited(), base);
            if (node != null) {
                var bin = SandboxHiddenRoots.canonical(node).getParent();
                if (bin != null && bin.getParent() != null) prefixes.add(bin.getParent());
            }
            var specs = npmPackages(runner, args);
            for (var prefix : prefixes) globalPackages(prefix, specs);
            var projects = new ArrayList<>(folders);
            projects.addAll(cliPrefixes);
            for (var folder : projects) projectFiles(folder, NPM_PROJECT_FILES);
        }

        /**
         * {@code prefix}'s global packages and settings, and the program npx runs from its {@code bin} for each of
         * {@code specs}.
         */
        private void globalPackages(Path prefix, List<String> specs) {
            var global = prefix.resolve("lib/node_modules");
            linkAndTarget(global, Shape.MISSING_FOLDER);
            linkAndTarget(prefix.resolve("etc/npmrc"), Shape.MISSING_FILE);
            var bins = new LinkedHashSet<String>();
            for (var spec : specs) {
                var name = packageName(spec);
                var bin = programName(name);
                if (bin != null) bins.add(bin);
                if (!name.isEmpty() && !name.contains("..")) bins.addAll(binNames(global.resolve(name)));
            }
            for (var bin : bins) linkAndTarget(prefix.resolve("bin").resolve(bin), Shape.ABSENT);
        }

        private void addPrefix(Set<Path> prefixes, Path npmrc, Path base) {
            var value = npmrcValue(npmrc, "prefix");
            if (value == null) return;
            var expanded = value.startsWith("~/") ? host.home().resolve(value.substring(2)).toString() : value;
            prefixes.addAll(pathsOf(List.of(expanded), base));
        }

        /**
         * uv's cache, the data folder holding its tools and Pythons, and its settings, as for npm those the arguments
         * name as well; the Python it runs a tool with where it has none of its own, as the server's {@code PATH}
         * finds it or as the arguments or {@code UV_PYTHON} name it; and its project files in each folder it may start
         * from, or that {@code --project} names, and every one above ({@link #UV_PROJECT_FILES}).
         */
        private void uvFiles(Run run, String runner, List<Path> folders, int depth) {
            ownCaches = true;
            var env = run.env();
            var args = run.args();
            var base = folders.getLast();
            var caches = new ArrayList<>(pathsOf(options(args, "--cache-dir"), base));
            caches.add(settingPath(run, xdg(run, "XDG_CACHE_HOME", ".cache").resolve("uv"), "UV_CACHE_DIR"));
            for (var cache : caches) {
                linkAndTarget(cache, Shape.MISSING_FOLDER);
                writes.add(cache);
            }
            var data = xdg(run, "XDG_DATA_HOME", ".local/share").resolve("uv");
            for (var name : List.of("UV_TOOL_DIR", "UV_PYTHON_INSTALL_DIR")) {
                var folder = settingPath(run, data, name);
                linkAndTarget(folder, Shape.MISSING_FOLDER);
                writes.add(folder);
            }
            linkAndTarget(data, Shape.MISSING_FOLDER);
            writes.add(data);
            linkAndTarget(xdg(run, "XDG_CONFIG_HOME", ".config").resolve("uv"), Shape.MISSING_FOLDER);
            var configFiles = new ArrayList<>(pathsOf(options(args, "--config-file"), base));
            var configFile = setting(env, "UV_CONFIG_FILE");
            if (configFile != null) configFiles.addAll(pathsOf(List.of(configFile), base));
            for (var file : configFiles) linkAndTarget(file, Shape.MISSING_FILE);

            program(run.running("python3"), depth);
            program(run.running("python"), depth);
            var pythons = new ArrayList<>(options(args, "--python", "-p"));
            var uvPython = setting(env, "UV_PYTHON");
            if (uvPython != null) pythons.add(uvPython);
            for (var python : pythons) {
                // Otherwise a version request, which uv meets from what PATH and its own data hold.
                if (python.contains("/")) program(run.running(python), depth);
            }

            var projects = new ArrayList<>(folders);
            projects.addAll(namedFolders(optionOrSetting(run, "--project", "UV_PROJECT"), base));
            var isUvx = "uvx".equals(runner);
            for (var folder : projects) projectFiles(folder, isUvx ? UVX_PROJECT_FILES : UV_PROJECT_FILES);
        }

        /**
         * The folders {@code values} name against {@code base}, each locked whole while it is not there, as the operator
         * ruled for uv's {@code --directory} and {@code --project} and npm's {@code --prefix} (JF-799): a command could
         * otherwise make it and fill it with a project of its own, where in a folder that is there each project file is
         * locked.
         */
        private List<Path> namedFolders(List<String> values, Path base) {
            var folders = pathsOf(values, base);
            for (var folder : folders) {
                if (!Files.exists(folder)) linkAndTarget(folder, Shape.MISSING_FOLDER);
            }
            return folders;
        }

        private void projectFiles(Path folder, List<Map.Entry<String, Shape>> names) {
            for (var at = folder; at != null; at = at.getParent()) {
                if (!Files.isDirectory(at)) continue;
                for (var name : names) linkAndTarget(at.resolve(name.getKey()), name.getValue());
            }
        }

        private Path xdg(Run run, String variable, String fallback) {
            return settingPath(run, host.home().resolve(fallback), variable);
        }

        /** The path the first of {@code names} set in {@code run}'s environment names, or {@code fallback}. */
        private static Path settingPath(Run run, Path fallback, String... names) {
            var value = setting(run.env(), names);
            var path = value == null ? null : pathOf(value, run.folder());
            return path == null ? fallback : path;
        }

        private static List<Path> pathsOf(List<String> values, Path base) {
            var paths = new ArrayList<Path>();
            for (var value : values) {
                var path = value.isBlank() ? null : pathOf(value, base);
                if (path != null) paths.add(path);
            }
            return paths;
        }

        /**
         * {@code path}'s own entry, where it is a link, and what it leads to, with each link on the way there; returns
         * what it leads to.
         */
        private Path linkAndTarget(Path path, Shape missing) {
            linksOn(path, true, 0);
            var entry = entry(path);
            if (missing == Shape.ABSENT) projectFiles.add(entry);
            var real = SandboxHiddenRoots.canonical(path);
            if (!real.equals(entry)) put(entry, Shape.MISSING_FILE);
            put(real, missing);
            return real;
        }

        /**
         * Each link a lookup of {@code path} passes through, its last name only where {@code withLast}, and those on the
         * way to where each leads: a command that pointed one elsewhere, such as a {@code current} folder link or
         * Homebrew's {@code opt/<formula>}, would carry the paths beneath it to files of its own. A link in a folder the
         * process could not write, such as macOS's {@code /var}, it cannot replace, but where it leads may pass through
         * one it can.
         */
        private void linksOn(Path path, boolean withLast, int depth) {
            var at = path.getRoot();
            if (at == null || depth >= LINK_DEPTH) return;
            var names = path.getNameCount() - (withLast ? 0 : 1);
            for (int i = 0; i < names; i++) {
                var next = at.resolve(path.getName(i));
                if (Files.isSymbolicLink(next)) {
                    if (couldWrite(at)) {
                        put(next, Shape.MISSING_FILE);
                    } else if (!host.home().startsWith(next)) {
                        heldLinks.add(next);
                    }
                    try {
                        linksOn(at.resolve(Files.readSymbolicLink(next)).normalize(), true, depth + 1);
                    } catch (IOException _) {
                        // Gone since the check: nothing on its way to lock.
                    }
                }
                at = SandboxHiddenRoots.canonical(next);
            }
        }

        /**
         * Locks {@code path} by what stands there: where nothing does, as {@code missing}, and only where a process could
         * make it. In a folder its owner made read-only a mount over it would leave an entry on the host (measured), so
         * there its first missing name is {@link Shape#ABSENT}, and {@link #build} seals the folder.
         */
        private void put(Path path, Shape missing) {
            if (host.home().startsWith(path) || locked.containsKey(path)) return;
            if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
                locked.put(path, Files.isSymbolicLink(path) ? Shape.LINK : Shape.PRESENT);
                return;
            }
            var folder = folderToMakeIn(path);
            if (folder == null) return;
            if (heldByModeAlone(folder)) {
                locked.putIfAbsent(folder.resolve(folder.relativize(path).getName(0)), Shape.ABSENT);
            } else {
                locked.put(path, missing);
            }
        }

        private ProgramLock build(Predicate<Path> mayLock) {
            var lockable = locked.entrySet().stream().filter(e -> mayLock.test(e.getKey())).toList();
            var kept = new ArrayList<LockedPath>();
            for (var e : lockable) {
                // One in a locked folder is locked with it, and on Linux a placeholder inside a read-only bind fails.
                if (lockable.stream().noneMatch(other -> !other.getKey().equals(e.getKey())
                        && e.getKey().startsWith(other.getKey()))) {
                    kept.add(new LockedPath(e.getKey(), e.getValue()));
                }
            }
            var pinned = new TreeSet<Path>(Comparator.comparingInt(Path::getNameCount).thenComparing(Path::toString));
            var held = Stream.concat(kept.stream().map(LockedPath::path), heldLinks.stream().filter(mayLock)).toList();
            for (var path : held) {
                for (var above = path.getParent(); above != null && above.getParent() != null; above = above.getParent()) {
                    var folder = above;
                    if (movable(folder) && kept.stream().noneMatch(k -> folder.startsWith(k.path()))) pinned.add(folder);
                }
            }
            var sealed = kept.stream().filter(l -> l.shape() != Shape.PRESENT).map(l -> l.path().getParent())
                    .filter(Objects::nonNull).distinct().filter(this::heldByModeAlone)
                    .map(folder -> new SealedFolder(folder, subfolders(folder))).toList();
            return new ProgramLock(List.copyOf(kept), List.copyOf(pinned), sealed, ownCaches);
        }

        /** Whether a process of JClaw's user could rename {@code folder}, or make it where it is missing. */
        private boolean movable(Path folder) {
            if (!Files.exists(folder, LinkOption.NOFOLLOW_LINKS)) return folderToMakeIn(folder) != null;
            var parent = folder.getParent();
            return parent != null && couldWrite(parent);
        }

        private boolean couldWrite(Path folder) {
            return HarnessSandbox.couldWrite(folder, host.uid());
        }

        /** Whether only its mode keeps a process of JClaw's user from writing {@code folder}, which that user owns. */
        private boolean heldByModeAlone(Path folder) {
            return !Files.isWritable(folder) && couldWrite(folder);
        }

        /** The folders in {@code folder}, none where it cannot be read. */
        private static List<Path> subfolders(Path folder) {
            try (var entries = Files.list(folder)) {
                return entries.filter(e -> Files.isDirectory(e, LinkOption.NOFOLLOW_LINKS)).sorted().toList();
            } catch (IOException | UncheckedIOException _) {
                return List.of();
            }
        }

        /**
         * The values uv's {@code option} takes in {@code run}'s arguments, or else its {@code setting} in the environment,
         * which the option overrides (measured with uv 0.9.9).
         */
        private static List<String> optionOrSetting(Run run, String option, String setting) {
            var values = options(run.args(), option);
            var value = setting(run.env(), setting);
            return values.isEmpty() && value != null ? List.of(value) : values;
        }

        /**
         * The values {@code args} gives {@code names}, as {@code name value} or {@code name=value}, up to a {@code --}, past
         * which every word is the command's.
         */
        private static List<String> options(List<String> args, String... names) {
            var values = new ArrayList<String>();
            for (int i = 0; i < args.size() && !"--".equals(args.get(i)); i++) {
                var arg = args.get(i);
                for (var name : names) {
                    if (arg.equals(name) && i + 1 < args.size()) {
                        values.add(args.get(i + 1));
                    } else if (arg.startsWith(name + "=")) {
                        values.add(arg.substring(name.length() + 1));
                    }
                }
            }
            return values;
        }

        /**
         * npx's own words, those ahead of the package it runs: it hands that package every word after it, where
         * {@code npm exec} reads options after the package as its own (npm 12.2.1). Null where an option ahead of the
         * package is not one this knows, or one that takes a value is followed by a word starting with -: npm 12.2.1's npx
         * then gives the option the next word unless npm's own definitions call it a switch, which this does not hold.
         */
        private static @Nullable List<String> npxOwnArgs(List<String> args) {
            var i = 0;
            while (i < args.size()) {
                var arg = args.get(i);
                if (!arg.startsWith("-") || "--".equals(arg)) return args.subList(0, i);
                if (arg.contains("=") || NPX_SWITCHES.contains(arg)) {
                    i++;
                } else if (!NPM_OPTIONS_WITH_VALUE.contains(arg) || i + 1 < args.size() && args.get(i + 1).startsWith("-")) {
                    return null;
                } else {
                    i += 2;
                }
            }
            return args;
        }

        /**
         * The packages npm runs: the first word that is no option, after {@code npm}'s own subcommand, and each
         * {@code --package}.
         */
        private static List<String> npmPackages(String runner, List<String> args) {
            var specs = new ArrayList<>(options(args, "-p", "--package"));
            var skip = "npm".equals(runner) ? 1 : 0;
            var i = 0;
            while (i < args.size()) {
                var arg = args.get(i);
                if (arg.startsWith("-")) {
                    if (NPM_OPTIONS_WITH_VALUE.contains(arg)) i++;
                    i++;
                } else if (skip-- > 0) {
                    i++;
                } else {
                    specs.add(arg);
                    break;
                }
            }
            return specs;
        }

        /** {@code spec}'s package name: {@code @scope/name} or {@code name}, with no version. */
        private static String packageName(String spec) {
            var at = spec.indexOf('@', spec.startsWith("@") ? 1 : 0);
            return at < 0 ? spec : spec.substring(0, at);
        }

        /** The program npx looks for under a package's name: the name without its scope, where it can be a file's name. */
        private static @Nullable String programName(String packageName) {
            var name = packageName.substring(packageName.lastIndexOf('/') + 1);
            name = name.substring(name.lastIndexOf(':') + 1);
            return name.isEmpty() || ".".equals(name) || "..".equals(name) ? null : name;
        }

        /** The programs an installed package names in its {@code package.json}'s {@code bin}. */
        private static List<String> binNames(Path packageFolder) {
            var manifest = packageFolder.resolve("package.json");
            if (!Files.isRegularFile(manifest)) return List.of();
            try {
                var json = JsonParser.parseString(Files.readString(manifest)).getAsJsonObject();
                var bin = json.get("bin");
                var names = new ArrayList<String>();
                if (bin != null && bin.isJsonObject()) {
                    names.addAll(bin.getAsJsonObject().keySet());
                } else if (bin != null && bin.isJsonPrimitive() && json.has("name") && json.get("name").isJsonPrimitive()) {
                    names.add(json.get("name").getAsString());
                }
                return names.stream().map(Collector::programName).filter(Objects::nonNull).toList();
            } catch (IOException | RuntimeException _) {
                return List.of();
            }
        }

        private static @Nullable String npmrcValue(Path file, String key) {
            if (!Files.isRegularFile(file)) return null;
            try {
                for (var line : Files.readAllLines(file)) {
                    var text = line.strip();
                    if (!text.startsWith(key)) continue;
                    var rest = text.substring(key.length()).strip();
                    if (rest.startsWith("=") && !rest.substring(1).isBlank()) return rest.substring(1).strip();
                }
            } catch (IOException _) {
                return null;
            }
            return null;
        }

        /** The folder a process of JClaw's user would make missing {@code path} in, or null where it could not. */
        private @Nullable Path folderToMakeIn(Path path) {
            var existing = path.getParent();
            while (existing != null && !Files.exists(existing, LinkOption.NOFOLLOW_LINKS)) existing = existing.getParent();
            return existing != null && Files.isDirectory(existing) && couldWrite(existing) ? existing : null;
        }

        /** {@code path} at its folder's canonical path, a link at its end left as it is: what a rule on the entry names. */
        private static Path entry(Path path) {
            var parent = path.getParent();
            var name = path.getFileName();
            return parent == null || name == null ? path : SandboxHiddenRoots.canonical(parent).resolve(name);
        }

        /** The file {@code run}'s program leads to where that is env, or its name where it is found nowhere; else null. */
        private static @Nullable String envFile(Run run) {
            if (nameOnAny(run, ENV_NAMES) == null) return null;
            return filesLedTo(run).map(Path::toString).findFirst().orElseGet(run::program);
        }

        /** The {@code #!} line at the start of {@code file}, which {@code run} starts: null where it is no script. */
        private static @Nullable Shebang shebang(Path file, Run run) {
            byte[] head;
            try (var in = Files.newInputStream(file)) {
                head = in.readNBytes(SHEBANG_BYTES);
            } catch (IOException _) {
                return null;
            }
            return LoosenedServerPrograms.shebang(head, MAC, run.env(), name -> envFile(run.running(name)));
        }
    }

    /**
     * What a {@code #!} line starts.
     *
     * @param interpreter the program the kernel starts
     * @param args        the words the kernel hands it ahead of the script
     * @param env         what env runs of those words, where the interpreter is env, else null
     */
    public record Shebang(String interpreter, List<String> args, @Nullable EnvRun env) {
        /** The program that reads the script and the words the line gives it, past env; none where env is given none. */
        public List<String> words() {
            return env == null ? Stream.concat(Stream.of(interpreter), args.stream()).toList() : env.words();
        }

        /**
         * Whether the line says for certain which program that is: not where {@link EnvReader} could not read env's words
         * exactly, where they name no program, so env takes one from the words the script is started with, nor where they
         * name another env, which reads the rest itself.
         */
        public boolean exact() {
            if (env == null) return true;
            return env.exact() && !env.words().isEmpty() && !ENV_NAMES.contains(baseName(env.words().getFirst()));
        }
    }

    /**
     * {@link Collector#shebang(Path, Run)} for a file starting with {@code start}, as macOS's kernel reads it, or Linux's
     * where not {@code mac}; public so a test can pin both on any host. Both end the line at a newline, macOS's at a
     * {@code #} too, and part words at spaces and tabs alone, keeping a carriage return. macOS hands the interpreter each
     * word after its name, and starts no line that does not end in its 512 bytes (measured on macOS 27.2.1 and 27.3).
     * Linux hands it the rest of the line as one argument, which {@code env} looks up whole unless it opens with an option,
     * and of a line lacking a newline in its 256 bytes keeps 255, starting it only where the interpreter's name ends inside
     * them (fs/binfmt_script.c; measured on Linux 7.0.14: env ran a program named by the cut argument, and one named
     * {@code echo x} for {@code env echo x}). Where {@code envFile} gives the file the interpreter leads to, that is env,
     * and {@link EnvReader} reads its words, {@code env} being the environment it is started with. Of the envs macOS
     * starts, its own and GNU's hand the program a {@code -S} word that follows it, where uutils' splits that word too.
     */
    @SuppressWarnings("java:S4276") // a UnaryOperator could not say the name is never null and the file may be
    public static @Nullable Shebang shebang(byte[] start, boolean mac, Map<String, String> env,
            Function<String, @Nullable String> envFile) {
        var line = shebangLine(start, mac);
        if (line == null) return null;
        var words = Arrays.asList(SPACES_OR_TABS.split(line));
        var name = words.getFirst();
        if (!mac && words.size() > 1) words = List.of(name, trimSpacesAndTabs(line.substring(name.length())));
        var file = envFile.apply(name);
        if (file == null) return new Shebang(name, words.subList(1, words.size()), null);
        var mayBeUutils = !mac || !MAC_ENV.equals(file) && !GNU_ENV_NAMES.contains(baseName(file));
        return new Shebang(name, words.subList(1, words.size()), new EnvReader(words, env, mayBeUutils).read());
    }

    /**
     * The {@code #!} line {@code start} opens with, as {@link #shebang(byte[], boolean, Map, Function)} reads it: past the
     * {@code #!}, cut at a NUL and trimmed of spaces and tabs; null where the kernel starts no line, or the line names
     * nothing.
     */
    private static @Nullable String shebangLine(byte[] start, boolean mac) {
        var limit = mac ? MAC_SHEBANG_BYTES : LINUX_SHEBANG_BYTES;
        var length = Math.min(start.length, limit);
        if (length < 2 || start[0] != '#' || start[1] != '!') return null;
        var end = indexOf(start, mac ? "\n#" : "\n", length);
        if (end < 0 && length == limit) {
            if (mac) return null;
            end = limit - 1;
            if (!interpreterEndsBefore(start, end)) return null;
        } else if (end < 0) {
            end = length;
        }
        var nul = indexOf(start, "\0", end);
        var line = trimSpacesAndTabs(new String(start, 2, (nul < 0 ? end : nul) - 2, StandardCharsets.UTF_8));
        return line.isEmpty() ? null : line;
    }

    /** Whether the interpreter's name, after any spaces and tabs past the {@code #!}, ends before {@code end}. */
    private static boolean interpreterEndsBefore(byte[] line, int end) {
        var i = 2;
        while (i < end && (line[i] == ' ' || line[i] == '\t')) i++;
        if (i == end) return false;
        for (; i < end; i++) {
            if (line[i] == ' ' || line[i] == '\t' || line[i] == 0) return true;
        }
        return false;
    }

    /** Where the first of {@code wanted} stands past the {@code #!} and ahead of {@code end}, or -1. */
    private static int indexOf(byte[] bytes, String wanted, int end) {
        return IntStream.range(2, end).filter(i -> wanted.indexOf(bytes[i]) >= 0).findFirst().orElse(-1);
    }

    private static String trimSpacesAndTabs(String text) {
        var from = 0;
        var to = text.length();
        while (from < to && (text.charAt(from) == ' ' || text.charAt(from) == '\t')) from++;
        while (to > from && (text.charAt(to - 1) == ' ' || text.charAt(to - 1) == '\t')) to--;
        return text.substring(from, to);
    }

    private static @Nullable String setting(Map<String, String> env, String... names) {
        for (var name : names) {
            var value = env.get(name);
            if (value != null && !value.isBlank()) return value;
        }
        return null;
    }

    private static String baseName(String command) {
        var slash = command.lastIndexOf('/');
        return slash < 0 ? command : command.substring(slash + 1);
    }
}
