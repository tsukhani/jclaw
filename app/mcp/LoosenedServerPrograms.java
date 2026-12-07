package mcp;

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
import utils.SandboxHiddenRoots;
import utils.SubprocessEnv;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * What a loosened stdio MCP server's start runs (JF-731). While a server runs without the fence, may read files in
 * JClaw's own folders or may open apps, only the operator changes how it starts ({@link McpServerFence#startChangeRefusal}),
 * but the files it starts from may sit where the Main Agent's commands write: a command that changed them would have
 * the server run its code, at the next start, with what the operator let the server do (measured on macOS and Linux).
 * The operator's ruling (JF-731, 2026-12-07) locks them for every process behind the Main Agent's fence: its commands,
 * and a stdio server the operator has not loosened, which the Main Agent can start with a command of its own.
 *
 * <p>Locked: the command and each interpreter a {@code #!} line names, as the server's {@code PATH} finds them (for a
 * server run unfenced, JClaw's own too, which the JDK searches for the command), the link that named each, and the same
 * name in every {@code PATH} folder ahead of where it was found, so no program of a command's own comes first; a program
 * in a {@code bin} folder locks the installation above it, unless that holds many programs' ({@link #SHARED_PREFIXES},
 * the home folder, {@code ~/.local}); each argument naming a file; and for npm's and uv's runners their caches and
 * configuration. Not locked, and so left open: code such a program loads from elsewhere, such as a module beside a
 * script, a {@code .pth} file in the user's site-packages or a module {@code python -m} names, and a program a shell
 * command line names.
 */
public final class LoosenedServerPrograms {

    /** How many {@code #!} lines deep a program's interpreters are followed. */
    private static final int INTERPRETER_DEPTH = 4;

    /** The longest {@code #!} line read; Linux reads 256 bytes of one. */
    private static final int SHEBANG_BYTES = 256;

    /** execvp's search path where the environment has none, on macOS and in glibc alike. */
    private static final String DEFAULT_PATH = "/usr/bin:/bin";

    private static final Set<String> NPM_RUNNERS = Set.of("npx", "npm");
    private static final Set<String> UV_RUNNERS = Set.of("uvx", "uv");

    /**
     * Folders that hold many programs' {@code bin} folders, where a program found directly in theirs locks only its own
     * file: locking the whole would take package managers and every other program there from the Main Agent.
     */
    private static final Set<String> SHARED_PREFIXES =
            Set.of("/", "/usr", "/usr/local", "/opt/homebrew", "/home/linuxbrew/.linuxbrew");

    /** env's options that take the next word as their value, which is then no program name. */
    private static final Set<String> ENV_OPTIONS_WITH_VALUE = Set.of("-u", "--unset", "-C", "--chdir", "-P");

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
     */
    public record Host(Path home, String jclawPath, Path workingFolder) {
        static Host current() {
            var path = System.getenv("PATH");
            return new Host(SandboxHiddenRoots.canonical(System.getProperty("user.home", "/")),
                    path == null ? DEFAULT_PATH : path, SandboxHiddenRoots.canonical(System.getProperty("user.dir", "/")));
        }
    }

    /**
     * The lock for this install now: the loosened stdio servers' starts, enabled or not, since the Main Agent may turn a
     * server on, kept as the Main Agent's fence keeps them ({@link HarnessSandbox.MainFence#withPrograms}).
     */
    public static ProgramLock current() {
        var starts = Tx.run(LoosenedServerPrograms::loosenedStarts);
        if (starts.isEmpty()) return ProgramLock.NONE;
        return HarnessSandbox.MainFence.current(WorkspaceFiles.workspaceRoot().toFile())
                .withPrograms(lockFor(starts, Host.current())).programs();
    }

    private static List<Start> loosenedStarts() {
        List<McpServer> rows = McpServer.find("transport = ?1", McpServer.Transport.STDIO).fetch();
        var starts = new ArrayList<Start>();
        for (var row : rows) {
            // A configuration JClaw cannot read starts nothing.
            if (!McpServerFence.loosened(row) || JsonCredential.MCP_SERVER.unreadableReason(row.configJson) != null) {
                continue;
            }
            var cfg = McpServerService.explodeConfigJson(row.transport, row.configJson);
            var command = cfg.command();
            if (command == null || command.isBlank()) continue;
            var env = SubprocessEnv.filteredHostEnv();
            env.putAll(cfg.env());
            starts.add(new Start(command, cfg.args(), env, row.runUnfenced));
        }
        return starts;
    }

    /** The lock for {@code starts} on {@code host}, before a fence keeps what it may; public so a test can pin it. */
    public static ProgramLock lockFor(List<Start> starts, Host host) {
        var collector = new Collector(host);
        for (var start : starts) collector.add(start);
        return collector.build();
    }

    private static final class Collector {
        private final Host host;
        private final Map<Path, Shape> locked = new LinkedHashMap<>();
        private boolean ownCaches;

        Collector(Host host) {
            this.host = host;
        }

        void add(Start start) {
            var paths = new LinkedHashSet<String>();
            paths.add(start.env().getOrDefault("PATH", DEFAULT_PATH));
            if (start.runUnfenced()) paths.add(host.jclawPath());
            program(start.command(), List.copyOf(paths), 0);
            for (var arg : start.args()) fileArgument(arg);
            var runner = baseName(start.command());
            if (NPM_RUNNERS.contains(runner)) npmFiles(start.env());
            if (UV_RUNNERS.contains(runner)) uvFiles(start.env());
        }

        /** {@code name} as execvp finds it: a path as given, or the first executable file in a {@code PATH} folder. */
        private void program(String name, List<String> paths, int depth) {
            if (name.isBlank() || depth > INTERPRETER_DEPTH) return;
            if (name.contains("/")) {
                var given = pathOf(name);
                if (given != null) executable(given, paths, depth);
                return;
            }
            for (var pathEnv : paths) {
                for (var dir : pathEnv.split(":", -1)) {
                    var folder = dir.isEmpty() ? host.workingFolder() : pathOf(dir);
                    if (folder == null) continue;
                    var candidate = folder.resolve(name);
                    if (Files.isRegularFile(candidate) && Files.isExecutable(candidate)) {
                        executable(candidate, paths, depth);
                        break;
                    }
                    // Ahead of the one found, or in every folder where none is: a program the command left here would
                    // come first.
                    put(entry(candidate), false);
                }
            }
        }

        private void executable(Path file, List<String> paths, int depth) {
            var real = linkAndTarget(file, false);
            put(installation(real), false);
            var interpreter = interpreter(real);
            if (interpreter.isEmpty()) return;
            program(interpreter.getFirst(), paths, depth + 1);
            if (interpreter.size() > 1) program(interpreter.get(1), paths, depth + 1);
        }

        /**
         * The folder above {@code real}'s {@code bin} folder, where its installation keeps the rest of it (npm's package
         * for {@code npx}, {@code lib/node_modules} beside {@code node}), unless that folder holds many programs'.
         */
        private Path installation(Path real) {
            var folder = real.getParent();
            if (folder == null || folder.getFileName() == null || !"bin".equals(folder.getFileName().toString())) {
                return real;
            }
            var prefix = folder.getParent();
            if (prefix == null) return real;
            var shared = SHARED_PREFIXES.contains(prefix.toString()) || host.home().startsWith(prefix)
                    || prefix.equals(host.home().resolve(".local"));
            return shared ? real : prefix;
        }

        private void fileArgument(String arg) {
            var values = new ArrayList<>(List.of(arg));
            var equals = arg.indexOf('=');
            if (arg.startsWith("-") && equals > 0) values.add(arg.substring(equals + 1));
            for (var value : values) {
                var path = value.isEmpty() ? null : pathOf(value);
                if (path != null && Files.isRegularFile(path)) linkAndTarget(path, false);
            }
        }

        private void npmFiles(Map<String, String> env) {
            ownCaches = true;
            lockFolder(setting(env, "npm_config_cache", "NPM_CONFIG_CACHE"), host.home().resolve(".npm"));
            var userConfig = setting(env, "npm_config_userconfig", "NPM_CONFIG_USERCONFIG");
            var config = userConfig == null ? null : pathOf(userConfig);
            linkAndTarget(config == null ? host.home().resolve(".npmrc") : config, false);
        }

        private void uvFiles(Map<String, String> env) {
            ownCaches = true;
            lockFolder(setting(env, "UV_CACHE_DIR"), xdg(env, "XDG_CACHE_HOME", ".cache").resolve("uv"));
            lockFolder(setting(env, "UV_TOOL_DIR"), null);
            lockFolder(setting(env, "UV_PYTHON_INSTALL_DIR"), null);
            lockFolder(null, xdg(env, "XDG_DATA_HOME", ".local/share").resolve("uv"));
            lockFolder(null, xdg(env, "XDG_CONFIG_HOME", ".config").resolve("uv"));
            var configFile = setting(env, "UV_CONFIG_FILE");
            var file = configFile == null ? null : pathOf(configFile);
            if (file != null) linkAndTarget(file, false);
        }

        private Path xdg(Map<String, String> env, String variable, String fallback) {
            var set = setting(env, variable);
            var path = set == null ? null : pathOf(set);
            return path != null ? path : host.home().resolve(fallback);
        }

        private void lockFolder(@Nullable String setting, @Nullable Path fallback) {
            var path = setting == null ? fallback : pathOf(setting);
            if (path != null) linkAndTarget(path, true);
        }

        /** {@code path}'s own entry, where it is a link, and what it leads to; returns the latter. */
        private Path linkAndTarget(Path path, boolean folder) {
            var entry = entry(path);
            var real = SandboxHiddenRoots.canonical(path);
            if (!real.equals(entry)) put(entry, false);
            put(real, folder);
            return real;
        }

        private void put(Path path, boolean folder) {
            if (host.home().startsWith(path) || locked.containsKey(path)) return;
            var shape = shapeOf(path, folder);
            if (shape != null) locked.put(path, shape);
        }

        private ProgramLock build() {
            var kept = new ArrayList<LockedPath>();
            for (var e : locked.entrySet()) {
                // One in a locked folder is locked with it, and on Linux a placeholder inside a read-only bind fails.
                if (locked.keySet().stream().noneMatch(other -> !other.equals(e.getKey()) && e.getKey().startsWith(other))) {
                    kept.add(new LockedPath(e.getKey(), e.getValue()));
                }
            }
            var pinned = new TreeSet<Path>(Comparator.comparingInt(Path::getNameCount).thenComparing(Path::toString));
            for (var l : kept) {
                for (var above = l.path().getParent(); above != null && above.getParent() != null; above = above.getParent()) {
                    var folder = above;
                    if (movable(folder) && kept.stream().noneMatch(k -> folder.startsWith(k.path()))) pinned.add(folder);
                }
            }
            return new ProgramLock(List.copyOf(kept), List.copyOf(pinned), ownCaches);
        }

        /** Whether a process of JClaw's user could rename {@code folder}, or make it where it is missing. */
        private static boolean movable(Path folder) {
            if (!Files.exists(folder, LinkOption.NOFOLLOW_LINKS)) return creatable(folder);
            var parent = folder.getParent();
            return parent != null && Files.isWritable(parent);
        }

        /** A path, absolute and normalized: as given, or against the working folder. */
        private @Nullable Path pathOf(String value) {
            try {
                var path = Path.of(value);
                return (path.isAbsolute() ? path : host.workingFolder().resolve(path)).normalize();
            } catch (InvalidPathException _) {
                return null;
            }
        }
    }

    /**
     * What {@code path}'s locked form needs on Linux: a link, which no mount pins; something there, bound read-only; or
     * nothing there, made first where the process could make it, and otherwise left, since it can make nothing there.
     */
    private static @Nullable Shape shapeOf(Path path, boolean folder) {
        if (Files.isSymbolicLink(path)) return Shape.LINK;
        if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return Shape.PRESENT;
        if (!creatable(path)) return null;
        return folder ? Shape.MISSING_FOLDER : Shape.MISSING_FILE;
    }

    private static boolean creatable(Path path) {
        var existing = path.getParent();
        while (existing != null && !Files.exists(existing, LinkOption.NOFOLLOW_LINKS)) existing = existing.getParent();
        return existing != null && Files.isDirectory(existing) && Files.isWritable(existing);
    }

    /** {@code path} at its folder's canonical path, a link at its end left as it is: what a rule on the entry names. */
    private static Path entry(Path path) {
        var parent = path.getParent();
        var name = path.getFileName();
        return parent == null || name == null ? path : SandboxHiddenRoots.canonical(parent).resolve(name);
    }

    /**
     * The program a {@code #!} line at the start of {@code file} names, then for {@code env} the name it runs: empty
     * where {@code file} is no script.
     */
    private static List<String> interpreter(Path file) {
        byte[] head;
        try (var in = Files.newInputStream(file)) {
            head = in.readNBytes(SHEBANG_BYTES);
        } catch (IOException _) {
            return List.of();
        }
        var text = new String(head, StandardCharsets.UTF_8);
        if (!text.startsWith("#!")) return List.of();
        var end = text.indexOf('\n');
        var words = (end < 0 ? text.substring(2) : text.substring(2, end)).strip().split("\\s+");
        if (words.length == 0 || words[0].isEmpty()) return List.of();
        if (!"env".equals(baseName(words[0]))) return List.of(words[0]);
        for (int i = 1; i < words.length; i++) {
            var word = words[i];
            if (ENV_OPTIONS_WITH_VALUE.contains(word)) {
                i++;
            } else if (!word.startsWith("-") && !word.contains("=")) {
                return List.of(words[0], word);
            }
        }
        return List.of(words[0]);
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
