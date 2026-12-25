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
 * <p>Locked: the command and each interpreter a {@code #!} line names, as the server's {@code PATH} finds them (for a
 * server run unfenced, JClaw's own too, which the JDK searches for the command), and the same name in every {@code PATH}
 * folder ahead of where it was found, so no program of a command's own comes first; a program in a {@code bin} folder
 * locks the installation above it, unless that holds many programs' ({@link #SHARED_PREFIXES}, {@link #SHARED_IN_HOME},
 * the home folder), and in a conda environment its {@code bin} and {@code lib}; each argument naming a file; a folder
 * uv's {@code --directory} or {@code --project} or npm's {@code --prefix} names, as option or setting, that is not there
 * yet, whole; for npm's and uv's runners their caches, settings and project files, npm's global packages and the Python
 * uv runs a tool with, and the Python a uv run names by its absolute path; and every link a lookup of one of these
 * passes through, a folder's included. On Linux no mount holds a link in place or keeps a file that is not there yet
 * from being made, so there the server's own start is refused instead ({@link #startRefusal}, JF-797). Not loosened at
 * all (JF-799): a server whose command is a shell given a command line ({@link #commandLineRefusal}), since the lock
 * would read the shell and not what the line runs, and a uv run whose Python no absolute path names
 * ({@link #uvPythonRefusal}); nor one that starts through a script whose {@code #!} line does not say for certain which
 * program env runs ({@link #shebangRefusal}, JF-859).
 * Not locked, as the operator accepted (JF-731, JF-799): code such a program loads from
 * elsewhere, such as a module beside a script, a {@code .pth} file in the user's site-packages or a module
 * {@code python -m} names; a program a runner other than npm's and uv's starts; and a file an argument names that is not
 * there yet, since no rule tells which free-form arguments name files. Accepted under the operator's rule of gating only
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

    private static final Set<String> NPM_RUNNERS = Set.of("npx", "npm");
    private static final Set<String> UV_RUNNERS = Set.of("uvx", "uv");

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
     * the server's settings name the real path, and where one of npm's or uv's project files, or npm's global program for
     * the package, was made after the operator's save recorded each there by its {@link #identity} ({@code saved}, null
     * where there is no record, which is refused too where the start looks for any), until the operator saves the
     * server again. A link in a folder of JClaw's user's own counts at any mode, since a command could have pointed it
     * elsewhere and then made the folder read-only (JF-829). Only a path {@code mayLock} keeps counts, as the fence locks
     * only those. Public so a test can pin it on any host.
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
                .map(l -> "%s leads to %s".formatted(l.path(), SandboxHiddenRoots.canonical(l.path())))
                .toList();
        if (links.isEmpty()) return null;
        return ("MCP server '%s' is not started: what it starts goes through a link the Main Agent's commands could"
                + " replace, and on Linux the fence cannot hold a link in place: %s. Name the real path in the server's"
                + " command, arguments or environment instead, or put what the link leads to in place of the link.")
                .formatted(name, String.join("; ", links));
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
        var kept = lock.locked().stream().map(LockedPath::path).collect(Collectors.toSet());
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

    /**
     * Why {@code row}'s fence may not be loosened as it would start, or null where it may: its command is a shell given a
     * command line, and the lock reads the shell as the program, not what the line runs, so the operator ruled that such
     * a server is not loosened and is pointed at the program directly (JF-799).
     */
    public static @Nullable String commandLineRefusal(McpServer row) {
        var server = configured(row);
        if (server == null || !startsACommandLine(server.start(), Host.current())) return null;
        return ("MCP server '%s' cannot run without the fence, read files in JClaw's own folders or open apps while its"
                + " command is a shell given a command line, as with -c: JClaw keeps what such a server starts from"
                + " changing, and cannot tell what that line starts. Make the server's command the program the line runs,"
                + " with its arguments.").formatted(row.name);
    }

    /**
     * Whether {@code start} runs a shell given a command line ({@link #SHELLS}, {@link #PWSH}), directly or through
     * {@code env}, the shell named as installed or by a link to it found where the start would find it. Public so a
     * test can pin it on any host.
     */
    public static boolean startsACommandLine(Start start, Host host) {
        var collector = new Collector(host);
        var run = unwrapped(start, host, collector);
        if (run == null) return true;
        if (run.words().isEmpty()) return false;
        var shell = nameOnAny(collector, run.words().getFirst(), SHELL_NAMES, run.paths());
        if (shell == null) return false;
        var args = run.words().subList(1, run.words().size());
        var syntax = SHELLS.get(shell);
        return syntax == null ? pwshGivenACommandLine(args) : givenACommandLine(syntax, args);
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
        var collector = new Collector(host);
        collector.add(start);
        return List.copyOf(collector.unreadScripts);
    }

    /** What a start runs past each env in front of it, the PATHs that find it, and whether an env stood there. */
    private record Unwrapped(List<String> words, List<String> paths, boolean throughEnv) {}

    /** {@code start}'s words past each env in front of them; null where {@link EnvReader} cannot read env exactly. */
    private static @Nullable Unwrapped unwrapped(Start start, Host host, Collector collector) {
        var words = new ArrayList<String>();
        words.add(start.command());
        words.addAll(start.args());
        List<String> run = words;
        var paths = new ArrayList<>(searchPaths(start, host));
        var throughEnv = false;
        while (!run.isEmpty() && nameOnAny(collector, run.getFirst(), Set.of("env"), paths) != null) {
            var envRun = new EnvReader(run).read();
            if (!envRun.exact()) return null;
            run = envRun.words();
            paths.addAll(envRun.paths());
            throughEnv = true;
        }
        return new Unwrapped(run, paths, throughEnv);
    }

    private static final String UV_PYTHON_REFUSAL = "MCP server '%s' cannot run without the fence, read files in JClaw's"
            + " own folders or open apps while uv picks the Python it runs: JClaw keeps what such a server starts from"
            + " changing, and cannot tell which Python uv will find. Name the Python interpreter by its full path with"
            + " --python, before the program uv runs.";

    private static final String UV_OPTION_REFUSAL = "MCP server '%s' cannot run without the fence, read files in JClaw's"
            + " own folders or open apps while uv takes an option JClaw does not know, %s: JClaw keeps what such a server"
            + " starts from changing, and cannot tell which Python uv will run. Name the Python interpreter by its full"
            + " path with --python, ahead of that option.";

    /**
     * Why {@code row}'s fence may not be loosened as it would start, or null where it may: it is a uv run
     * ({@link #uvPython}) and no absolute path names its Python, which uv would otherwise find on {@code PATH}, among
     * the versioned names in each folder, or in its own data, where the Main Agent's commands could put one of their
     * own; so the operator ruled that such a server is not loosened (JF-799).
     */
    public static @Nullable String uvPythonRefusal(McpServer row) {
        var server = configured(row);
        var python = server == null ? null : uvPython(server.start(), Host.current());
        if (python == null || python.path() != null) return null;
        var unknown = python.unknownOption();
        return unknown == null ? UV_PYTHON_REFUSAL.formatted(row.name) : UV_OPTION_REFUSAL.formatted(row.name, unknown);
    }

    /**
     * A uv run's Python: the absolute path that names it, or null where uv picks it; and, where no path was read, the
     * option of uv's ahead of where it would be named that this does not know, past which uv's own options cannot be
     * told from its program's.
     */
    public record UvPython(@Nullable String path, @Nullable String unknownOption) {}

    /**
     * The Python {@code start} runs with where it is a uv run, uvx, {@code uv tool run} or {@code uv run}, found as
     * {@link #startsACommandLine} finds a shell, env included; null where it is none, or where env's words cannot be read,
     * which that refuses. Public so a test can pin it on any host.
     */
    public static @Nullable UvPython uvPython(Start start, Host host) {
        var run = uvRun(start, host);
        return run == null ? null : run.python();
    }

    private record UvRun(UvPython python, List<String> paths) {}

    /**
     * {@link #uvPython} with the PATHs that find the program. uv's options are read as the clap of uv 0.9.9 and 0.13.7
     * read them, up to the program uv runs, which takes every word after it: the first {@code --python} or {@code -p}
     * counts, since both refused a second, and outweighs {@code UV_PYTHON}, as uv 0.9.9 ranked them. {@code UV_PYTHON}
     * counts only where no env stands in front, whose assignments, {@code -u} and {@code -i} may change it.
     */
    private static @Nullable UvRun uvRun(Start start, Host host) {
        var collector = new Collector(host);
        var run = unwrapped(start, host, collector);
        if (run == null || run.words().isEmpty()) return null;
        var words = run.words();
        var runner = uvRunner(collector, words.getFirst(), run.paths());
        if (runner == null) return null;
        var settingPython = run.throughEnv() ? null : setting(start.env(), "UV_PYTHON");
        var python = uvPythonIn(words, "uvx".equals(runner) ? UvStage.RUN : UvStage.UV, settingPython);
        return python == null ? null : new UvRun(python, run.paths());
    }

    /** How far uv's words have named the subcommand that runs a program: uv alone, {@code uv tool}, or a run. */
    private enum UvStage { UV, TOOL, RUN }

    /**
     * The Python uv's {@code words} name ahead of the program uv runs, as {@link #uvRun} reads them from stage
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

    /**
     * Which of uv's programs {@code word} starts: the one it leads to on any of {@code paths}, since uv 0.9.9's uv run
     * through a link named uvx acted as uv; else the name it is called by, which a shim such as mise's dispatches on.
     */
    private static @Nullable String uvRunner(Collector collector, String word, List<String> paths) {
        for (var path : paths) {
            var real = collector.program(word, List.of(path), 0);
            var name = real == null || real.getFileName() == null ? null : real.getFileName().toString();
            if (name != null && UV_RUNNERS.contains(name)) return name;
        }
        var given = baseName(word);
        return UV_RUNNERS.contains(given) ? given : null;
    }

    /** The one of {@code names} {@code word} names on any of {@code paths}, each searched alone, as env may; or null. */
    private static @Nullable String nameOnAny(Collector collector, String word, Set<String> names, List<String> paths) {
        for (var path : paths) {
            var name = collector.nameAmong(word, names, List.of(path));
            if (name != null) return name;
        }
        return null;
    }

    /**
     * Where a start's command is looked up: the server's {@code PATH}, and for one run unfenced JClaw's own, which the
     * JDK searches for the command.
     */
    private static List<String> searchPaths(Start start, Host host) {
        var paths = new LinkedHashSet<String>();
        paths.add(start.env().getOrDefault("PATH", DEFAULT_PATH));
        if (start.runUnfenced()) paths.add(host.jclawPath());
        return List.copyOf(paths);
    }

    /**
     * What env runs, as {@link EnvReader} read it: its program and that program's arguments, none if it runs none; every
     * PATH besides the server's it may search for it; the one it does search, and the folder it runs the program in, each
     * null where its words give none; and whether they were read exactly.
     */
    private record EnvRun(List<String> words, List<String> paths, @Nullable String path, @Nullable String folder,
            boolean exact) {}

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
     * <p>Not read exactly: a {@code -S} string {@link SplitString} cannot split; one inside another, which uutils 0.10.0's
     * env leaves unsplit; an option word after an assignment, which every env ran as the program, but for uutils
     * 0.10.0's, which split a {@code -S} there; an option none of them has; and {@code -f}, whose file may set
     * {@code PATH}. The words are then read on as they stand: a command line read so is refused, and a script's
     * interpreter read so is still locked, for a server that starts from it already.
     */
    private static final class EnvReader {
        private final List<String> rest;
        private final List<String> paths = new ArrayList<>();
        private @Nullable String programFolders;
        private @Nullable String folder;
        private boolean split;
        private boolean exact = true;

        /** @param words env's own name, then the words it is given */
        EnvReader(List<String> words) {
            rest = new ArrayList<>(words.subList(1, words.size()));
        }

        EnvRun read() {
            var options = true;
            var assigned = false;
            var i = 0;
            while (i < rest.size()) {
                var word = rest.get(i);
                if (assigned && word.startsWith("-")) exact = false;
                if (options && "--".equals(word)) {
                    options = false;
                    i++;
                } else if (options && word.startsWith("-")) {
                    i += option(i);
                } else if (word.contains("=")) {
                    if (word.startsWith("PATH=")) paths.add(word.substring("PATH=".length()));
                    assigned = true;
                    i++;
                } else {
                    break;
                }
            }
            var path = programFolders;
            if (path == null && !paths.isEmpty()) path = paths.getLast();
            return new EnvRun(rest.subList(i, rest.size()), paths, path, folder, exact);
        }

        /**
         * Reads the option word at {@code i} and the value it takes: returns how many words it took, none where a
         * {@code -S} string's words took their place in {@link #rest}, to be read next.
         */
        private int option(int i) {
            var option = optionIn(rest.get(i));
            var letter = option.letter();
            if (letter == 'i') paths.add(EXECVP_DEFAULT_PATH);
            if (ENV_VALUE_LETTERS.indexOf(letter) < 0) return 1;
            var value = option.attached();
            var taken = value == null && i + 1 < rest.size() ? 2 : 1;
            if (value == null) value = taken == 2 ? rest.get(i + 1) : "";
            switch (letter) {
                case 'S' -> {
                    split(i, i + taken, value);
                    return 0;
                }
                case 'P' -> {
                    paths.add(value);
                    programFolders = value;
                }
                case 'C' -> folder = value;
                case 'f' -> exact = false;
                case 'u' -> {
                    if ("PATH".equals(value)) paths.add(EXECVP_DEFAULT_PATH);
                }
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
        }

        private EnvOption optionIn(String word) {
            if ("-".equals(word)) return new EnvOption('i', null);
            return word.startsWith("--") ? longOption(word) : cluster(word);
        }

        private EnvOption longOption(String word) {
            if (word.length() > ENV_SPLIT_STRING.length() && word.startsWith(ENV_SPLIT_STRING)) {
                // uutils 0.10.0 splits whatever follows the name, which Linux hands env with the name in one word.
                var string = word.substring(ENV_SPLIT_STRING.length());
                return new EnvOption('S', string.startsWith("=") ? string.substring(1) : string);
            }
            var equals = word.indexOf('=');
            var name = word.substring(2, equals < 0 ? word.length() : equals);
            var letter = ENV_LONG_OPTIONS.stream().filter(o -> !name.isEmpty() && o.getKey().startsWith(name))
                    .map(Map.Entry::getValue).findFirst();
            if (letter.isEmpty()) {
                exact = false;
                return EnvOption.NONE;
            }
            return new EnvOption(letter.get(), equals < 0 ? null : word.substring(equals + 1));
        }

        /**
         * The option cluster {@code word}, read to its first value letter, which takes the rest of the cluster; each
         * {@code -i} ahead of that adds execvp's default to {@link #paths}.
         */
        private EnvOption cluster(String word) {
            for (int k = 1; k < word.length(); k++) {
                var c = word.charAt(k);
                if (ENV_VALUE_LETTERS.indexOf(c) >= 0) {
                    return new EnvOption(c, k + 1 < word.length() ? word.substring(k + 1) : null);
                }
                if (c == 'i') paths.add(EXECVP_DEFAULT_PATH);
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
     * and uutils 0.10.0's apply in a different order; {@link #words} then holds each as it is written.
     */
    private static final class SplitString {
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
                if (c == '$' && quote != '\'') exact = false;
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
        for (var name : List.of("sh", "bash", "rbash", "dash", "ash", "hush", "bosh", "zsh", "rzsh", "pdksh", "oksh",
                "loksh", "yash", "posh")) {
            shells.put(name, POSIX_SHELL);
        }
        var ksh = new ShellSyntax("c", "oOR", List.of(), POSIX_SHELL.valueLong(), true);
        for (var name : List.of("ksh", "ksh93", "rksh")) shells.put(name, ksh);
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
        for (var name : List.of("elvish", "xonsh", "osh", "ysh", "rc", "es")) shells.put(name, unread);
        return Map.copyOf(shells);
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
        /** Each script run whose {@code #!} line is not read exactly ({@link Shebang#exact}). */
        private final Set<Path> unreadScripts = new LinkedHashSet<>();
        private boolean ownCaches;

        Collector(Host host) {
            this.host = host;
        }

        void add(Start start) {
            var paths = searchPaths(start, host);
            var command = program(start.command(), paths, 0);
            var runner = baseName(start.command());
            var folders = new ArrayList<Path>();
            folders.add(host.workingFolder());
            // uv runs in the folder --directory names; and since an option after the command it runs is that
            // command's, which this reading cannot tell apart, both folders count.
            if (UV_RUNNERS.contains(runner)) {
                folders.addAll(namedFolders(optionOrSetting(start, "--directory", "UV_WORKING_DIRECTORY"),
                        host.workingFolder()));
            }
            for (var arg : start.args()) fileArgument(arg, folders);
            if (NPM_RUNNERS.contains(runner)) npmFiles(start, runner, paths, command, folders);
            if (UV_RUNNERS.contains(runner)) uvFiles(start, runner, paths, folders);
            var uv = uvRun(start, host);
            if (uv != null && uv.python().path() instanceof String python) interpreter(python, uv.paths());
        }

        /**
         * The Python a uv run names by its absolute path ({@link #uvPython}), locked as the command is; for a folder,
         * what uv 0.9.9 ran from it, its {@code bin/python3} or {@code bin/python}.
         */
        private void interpreter(String python, List<String> paths) {
            program(python, paths, 0);
            var folder = pathOf(python, host.workingFolder());
            if (folder == null || !Files.isDirectory(folder)) return;
            for (var name : List.of("bin/python3", "bin/python")) program(folder.resolve(name).toString(), paths, 0);
        }

        /**
         * {@code name} as execvp finds it: a path as given, or the first executable file in a {@code PATH} folder; returns
         * what it leads to, or null where it is found nowhere.
         */
        private @Nullable Path program(String name, List<String> paths, int depth) {
            return program(name, paths, host.workingFolder(), depth);
        }

        /** {@link #program(String, List, int)} for a process whose working folder is {@code base}. */
        private @Nullable Path program(String name, List<String> paths, Path base, int depth) {
            if (name.isBlank() || depth > INTERPRETER_DEPTH) return null;
            if (name.contains("/")) {
                var given = pathOf(name, base);
                return given == null ? null : executable(given, paths, depth);
            }
            Path found = null;
            for (var pathEnv : paths) {
                for (var dir : pathEnv.split(":", -1)) {
                    var folder = dir.isEmpty() ? base : pathOf(dir, base);
                    if (folder == null) continue;
                    var candidate = folder.resolve(name);
                    if (Files.isRegularFile(candidate) && Files.isExecutable(candidate)) {
                        var real = executable(candidate, paths, depth);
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

        /**
         * The program an env {@code #!} line runs, found as env finds it: on the {@code PATH} the line sets, its
         * {@code $PATH} standing for each one the server's start may have, and from the folder it names.
         */
        private void envProgram(Shebang shebang, String name, List<String> paths, int depth) {
            var base = shebang.folder() == null ? host.workingFolder() : pathOf(shebang.folder(), host.workingFolder());
            if (base == null) return;
            var own = shebang.path();
            List<String> searched;
            if (own == null) {
                searched = paths;
            } else if (own.contains("$PATH") || own.contains("${PATH}")) {
                searched = paths.stream().map(p -> own.replace("${PATH}", p).replace("$PATH", p)).distinct().toList();
            } else {
                searched = List.of(own);
            }
            program(name, searched, base, depth);
        }

        private Path executable(Path file, List<String> paths, int depth) {
            var real = linkAndTarget(file, Shape.MISSING_FILE);
            for (var part : installation(real)) put(part, Shape.MISSING_FOLDER);
            var shebang = shebang(real);
            if (shebang != null) {
                program(shebang.interpreter(), paths, depth + 1);
                if (shebang.program() != null) envProgram(shebang, shebang.program(), paths, depth + 1);
                if (!shebang.exact()) unreadScripts.add(real);
            }
            return real;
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
        private void npmFiles(Start start, String runner, List<String> paths, @Nullable Path command, List<Path> folders) {
            ownCaches = true;
            var env = start.env();
            var args = start.args();
            var base = host.workingFolder();
            var caches = new ArrayList<>(pathsOf(options(args, "--cache"), base));
            caches.add(settingPath(env, host.home().resolve(".npm"), "npm_config_cache", "NPM_CONFIG_CACHE"));
            for (var cache : caches) {
                linkAndTarget(cache, Shape.MISSING_FOLDER);
                writes.add(cache);
            }
            var userConfigs = new ArrayList<>(pathsOf(options(args, "--userconfig"), base));
            userConfigs.add(settingPath(env, host.home().resolve(".npmrc"), "npm_config_userconfig", "NPM_CONFIG_USERCONFIG"));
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
                addPrefix(prefixes, command.getParent().getParent().resolve("npmrc"));
            }
            for (var config : userConfigs) addPrefix(prefixes, config);
            var node = find("node", paths);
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

        private void addPrefix(Set<Path> prefixes, Path npmrc) {
            var value = npmrcValue(npmrc, "prefix");
            if (value == null) return;
            var expanded = value.startsWith("~/") ? host.home().resolve(value.substring(2)).toString() : value;
            prefixes.addAll(pathsOf(List.of(expanded), host.workingFolder()));
        }

        /**
         * uv's cache, the data folder holding its tools and Pythons, and its settings, as for npm those the arguments
         * name as well; the Python it runs a tool with where it has none of its own, as the server's {@code PATH}
         * finds it or as the arguments or {@code UV_PYTHON} name it; and its project files in each folder it may start
         * from, or that {@code --project} names, and every one above ({@link #UV_PROJECT_FILES}).
         */
        private void uvFiles(Start start, String runner, List<String> paths, List<Path> folders) {
            ownCaches = true;
            var env = start.env();
            var args = start.args();
            var base = folders.getLast();
            var caches = new ArrayList<>(pathsOf(options(args, "--cache-dir"), base));
            caches.add(settingPath(env, xdg(env, "XDG_CACHE_HOME", ".cache").resolve("uv"), "UV_CACHE_DIR"));
            for (var cache : caches) {
                linkAndTarget(cache, Shape.MISSING_FOLDER);
                writes.add(cache);
            }
            var data = xdg(env, "XDG_DATA_HOME", ".local/share").resolve("uv");
            for (var name : List.of("UV_TOOL_DIR", "UV_PYTHON_INSTALL_DIR")) {
                var folder = settingPath(env, data, name);
                linkAndTarget(folder, Shape.MISSING_FOLDER);
                writes.add(folder);
            }
            linkAndTarget(data, Shape.MISSING_FOLDER);
            writes.add(data);
            linkAndTarget(xdg(env, "XDG_CONFIG_HOME", ".config").resolve("uv"), Shape.MISSING_FOLDER);
            var configFiles = new ArrayList<>(pathsOf(options(args, "--config-file"), base));
            var configFile = setting(env, "UV_CONFIG_FILE");
            if (configFile != null) configFiles.addAll(pathsOf(List.of(configFile), base));
            for (var file : configFiles) linkAndTarget(file, Shape.MISSING_FILE);

            program("python3", paths, 0);
            program("python", paths, 0);
            var pythons = new ArrayList<>(options(args, "--python", "-p"));
            var uvPython = setting(env, "UV_PYTHON");
            if (uvPython != null) pythons.add(uvPython);
            for (var python : pythons) {
                // Otherwise a version request, which uv meets from what PATH and its own data hold.
                if (python.contains("/")) program(python, paths, 0);
            }

            var projects = new ArrayList<>(folders);
            projects.addAll(namedFolders(optionOrSetting(start, "--project", "UV_PROJECT"), base));
            for (var folder : projects) projectFiles(folder, "uvx".equals(runner) ? UVX_PROJECT_FILES : UV_PROJECT_FILES);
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

        /** The one of {@code names} {@code word} names, as given or as the file it leads to on {@code paths}; or null. */
        @Nullable String nameAmong(String word, Set<String> names, List<String> paths) {
            var given = baseName(word);
            if (names.contains(given)) return given;
            var real = program(word, paths, 0);
            var name = real == null || real.getFileName() == null ? null : real.getFileName().toString();
            return name != null && names.contains(name) ? name : null;
        }

        private @Nullable Path find(String name, List<String> paths) {
            for (var pathEnv : paths) {
                for (var dir : pathEnv.split(":", -1)) {
                    var folder = dir.isEmpty() ? host.workingFolder() : pathOf(dir, host.workingFolder());
                    var candidate = folder == null ? null : folder.resolve(name);
                    if (candidate != null && Files.isRegularFile(candidate) && Files.isExecutable(candidate)) return candidate;
                }
            }
            return null;
        }

        private Path xdg(Map<String, String> env, String variable, String fallback) {
            return settingPath(env, host.home().resolve(fallback), variable);
        }

        /** The path the first of {@code names} set in {@code env} names, or {@code fallback}. */
        private Path settingPath(Map<String, String> env, Path fallback, String... names) {
            var value = setting(env, names);
            var path = value == null ? null : pathOf(value, host.workingFolder());
            return path == null ? fallback : path;
        }

        private List<Path> pathsOf(List<String> values, Path base) {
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
            var held = new ArrayList<>(kept.stream().map(LockedPath::path).toList());
            heldLinks.stream().filter(mayLock).forEach(held::add);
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

        private static @Nullable Path pathOf(String value, Path base) {
            try {
                var path = Path.of(value);
                return (path.isAbsolute() ? path : base.resolve(path)).normalize();
            } catch (InvalidPathException _) {
                return null;
            }
        }

        /**
         * The values uv's {@code option} takes in the start's arguments, or else its {@code setting} in the environment,
         * which the option overrides (measured with uv 0.9.9).
         */
        private static List<String> optionOrSetting(Start start, String option, String setting) {
            var values = options(start.args(), option);
            var value = setting(start.env(), setting);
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

        /** The {@code #!} line at the start of {@code file}: null where {@code file} is no script. */
        private static @Nullable Shebang shebang(Path file) {
            byte[] head;
            try (var in = Files.newInputStream(file)) {
                head = in.readNBytes(SHEBANG_BYTES);
            } catch (IOException _) {
                return null;
            }
            return LoosenedServerPrograms.shebang(head, MAC);
        }
    }

    /**
     * What a {@code #!} line starts: its {@code interpreter}, and where that is {@code env}, the {@code program} env runs,
     * looked up on {@code path} where the line sets the {@code PATH} env searches, and from {@code folder} where it names
     * the folder env runs it in; each null where the line gives none. {@code exact} is false where the line does not say
     * for certain which program env starts: {@link EnvReader} could not read its words exactly, they name no program, so
     * env takes one from the words the script is started with, or they name another env, which reads the rest itself.
     */
    public record Shebang(String interpreter, @Nullable String program, @Nullable String path, @Nullable String folder,
            boolean exact) {}

    /**
     * {@link Collector#shebang(Path)} for a file starting with {@code start}, as macOS's kernel reads it, or Linux's where not
     * {@code mac}; public so a test can pin both on any host. Both end the line at a newline, macOS's at a {@code #} too,
     * and part words at spaces and tabs alone, keeping a carriage return. macOS hands the interpreter each word after its
     * name, and starts no line that does not end in its 512 bytes (measured on macOS 27.2.1 and 27.3). Linux hands it the
     * rest of the line as one argument, which {@code env} looks up whole unless it opens with an option, and of a line
     * lacking a newline in its 256 bytes keeps 255, starting it only where the interpreter's name ends inside them
     * (fs/binfmt_script.c; measured on Linux 7.0.14: env ran a program named by the cut argument, and one named
     * {@code echo x} for {@code env echo x}). {@link EnvReader} reads env's own words.
     */
    public static @Nullable Shebang shebang(byte[] start, boolean mac) {
        var line = shebangLine(start, mac);
        if (line == null) return null;
        var words = Arrays.asList(SPACES_OR_TABS.split(line));
        var name = words.getFirst();
        if (!"env".equals(baseName(name))) return new Shebang(name, null, null, null, true);
        if (!mac && words.size() > 1) words = List.of(name, trimSpacesAndTabs(line.substring(name.length())));
        var run = new EnvReader(words).read();
        if (run.words().isEmpty()) return new Shebang(name, null, null, null, false);
        var program = run.words().getFirst();
        return new Shebang(name, program, run.path(), run.folder(), run.exact() && !"env".equals(baseName(program)));
    }

    /**
     * The {@code #!} line {@code start} opens with, as {@link #shebang(byte[], boolean)} reads it: past the {@code #!},
     * cut at a NUL and trimmed of spaces and tabs; null where the kernel starts no line, or the line names nothing.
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
