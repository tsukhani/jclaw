package utils;

import org.jspecify.annotations.Nullable;
import play.Play;
import services.KeptSkillFiles;
import services.WorkspaceFiles;
import services.database.DatabaseService;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.stream.Stream;

/**
 * JCLAW-1452: the directories a sandboxed process may neither read nor write — JClaw's own
 * state, where the H2 file keeps third-party credentials in plaintext, its lock file the key
 * a client must present to the {@code AUTO_SERVER} TCP port, {@code certs/.env} the instance
 * secret, and {@code logs/application.log} the {@code exec:} and {@code args:} lines written
 * before {@link SecretRedactor} masked them, which the Main Agent alone may read
 * ({@link #closedToMainAgent}). {@code tools.HarnessSandbox} hides each one, then reopens a write
 * root or allowance that lies beneath it.
 */
public final class SandboxHiddenRoots {

    private static final List<String> STATE_DIRS = List.of("data", "certs", "conf", "logs");
    private static final String LOGS_DIR = "logs";
    private static final List<String> CLOSED_STATE_DIRS = List.of("data", "certs");
    private static final List<String> SECRET_STATE_DIRS = List.of("data", "certs", LOGS_DIR);
    private static final List<String> REPOSITORY_DIRS = List.of(".git", ".claude");
    /** Where macOS mounts its data volume, most of whose folders it shows at the root too, the name Seatbelt goes by. */
    private static final Path MAC_DATA_VOLUME = Path.of("/System/Volumes/Data");
    /**
     * What macOS takes at the front of a path to have no link in it followed. No program can use a link that leads to such
     * a path, but {@link Path#toRealPath} resolves one and keeps the prefix, giving a hidden folder a second name.
     */
    private static final Path MAC_NO_FOLLOW = Path.of("/.nofollow");

    private SandboxHiddenRoots() {}

    /**
     * {@link #current()} and {@link #repository()}: what a process whose sandbox is on may neither read nor write
     * (JF-1241), an exec {@code shell.sandbox} confines, a custom agent's, a stdio MCP server behind its fence and a
     * coding run {@code subagent.acp.sandbox} confines.
     */
    public static List<Path> confined() {
        var roots = new LinkedHashSet<>(current());
        roots.addAll(repository());
        return List.copyOf(roots);
    }

    /**
     * JClaw's own {@code .git} and {@code .claude} in its application folder, canonical, whether or not each exists: git
     * runs the hooks and aliases {@code .git/config} names, and Claude Code the hooks {@code .claude/}'s settings name,
     * as the operator in the checkout and in every worktree under {@code .claude/worktrees/}, each of which holds a
     * checkout's code, {@code certs/.env} and test data of its own (JF-1241). A bundle install has neither.
     */
    public static List<Path> repository() {
        return repositoryAsNamed().map(OwnFolders::real).toList();
    }

    private static Stream<Path> repositoryAsNamed() {
        var app = Play.applicationPath.toPath();
        return REPOSITORY_DIRS.stream().map(app::resolve);
    }

    /** What {@link #confined} lists, by the paths JClaw opens it at, no link followed. */
    public static List<Path> confinedAsNamed() {
        return Stream.concat(asNamed(STATE_DIRS).stream(), repositoryAsNamed()).toList();
    }

    /**
     * {@code data/}, {@code certs/}, {@code conf/} and {@code logs/} under the application root
     * and under the working directory, which H2's {@code ./data/jclaw} resolves against, plus the
     * backup directory and the folder of {@link KeptSkillFiles}, the credentials skill updates kept,
     * either of which an operator may move out of {@code data/}, and the folder in the workspace root
     * where JClaw builds an agent's copy of a skill ({@link WorkspaceFiles#skillStagingRoot}), which
     * holds the credentials an update carries over, and the one holding loosened MCP servers' own runner
     * files ({@link WorkspaceFiles#mcpRunnerFilesRoot}). Each where {@link OwnFolders} found it, canonical, because Seatbelt
     * matches after symlink resolution. A root nested in another is kept, so
     * {@link #beneath} sees the default {@code data/backups}.
     */
    public static List<Path> current() {
        return roots(STATE_DIRS);
    }

    /**
     * {@link #current()} without {@code conf/}, which holds no secret: JClaw's secret folders, which a coding run the
     * operator approved to edit JClaw's own files still may neither read nor write (JF-339).
     */
    public static List<Path> secrets() {
        return roots(SECRET_STATE_DIRS);
    }

    /**
     * {@link #secrets()} but for the entry of the backup folder, which the Main Agent may read. A folder the backup folder's
     * path leads to as well has an entry of its own, so it stays.
     */
    public static List<Path> secretsButBackups() {
        return found(asNamed(SECRET_STATE_DIRS, List.of()));
    }

    /** {@link #secretsButBackups()} without {@code logs/}: what the Main Agent may not read either (JF-1767). */
    public static List<Path> closedToMainAgent() {
        return found(asNamed(CLOSED_STATE_DIRS, List.of()));
    }

    /** {@code logs/}, in each place {@link #current()} takes it from. */
    public static List<Path> logs() {
        return found(stateAsNamed(List.of(LOGS_DIR)).toList());
    }

    /**
     * Whether the operator names the backup folder by a path inside one of {@link #secretsButBackups}, by any name JClaw has
     * for that one and no link followed. A path from elsewhere may lead into one by a link a command made.
     */
    public static boolean backupsNamedInASecretFolder() {
        var named = DatabaseService.backupsDirAsNamed().toAbsolutePath().normalize();
        var byInstallName = SECRET_STATE_DIRS.stream().map(OwnFolders.installAsNamed()::resolve);
        return Stream.of(asNamed(SECRET_STATE_DIRS, List.of()).stream(), byInstallName, secretsButBackups().stream())
                .flatMap(roots -> roots).map(p -> p.toAbsolutePath().normalize())
                .anyMatch(p -> named.startsWith(p) && !named.equals(p));
    }

    private static List<Path> roots(List<String> stateDirs) {
        return found(asNamed(stateDirs));
    }

    private static List<Path> found(List<Path> named) {
        return named.stream().map(OwnFolders::real).distinct().toList();
    }

    private static List<Path> asNamed(List<String> stateDirs) {
        return asNamed(stateDirs, List.of(DatabaseService.backupsDirAsNamed()));
    }

    private static List<Path> asNamed(List<String> stateDirs, List<Path> backups) {
        var workspaces = WorkspaceFiles.workspaceRootAsNamed().toAbsolutePath().normalize();
        var inWorkspaces = Stream.of(WorkspaceFiles.skillStagingRoot(), WorkspaceFiles.mcpRunnerFilesRoot())
                .map(dir -> workspaces.resolve(dir.getFileName()));
        return Stream.of(stateAsNamed(stateDirs), backups.stream(), Stream.of(KeptSkillFiles.rootAsNamed()), inWorkspaces)
                .flatMap(named -> named).toList();
    }

    private static Stream<Path> stateAsNamed(List<String> stateDirs) {
        var bases = new ArrayList<Path>();
        bases.add(Play.applicationPath.toPath());
        var cwd = System.getProperty("user.dir", "");
        if (!cwd.isBlank()) bases.add(Path.of(cwd));
        return bases.stream().flatMap(base -> stateDirs.stream().map(base::resolve));
    }

    /**
     * {@code path} in canonical form when it lies strictly beneath one of the canonical
     * {@code hidden} roots and holds none of them, else null. A grant equal to a root, or holding
     * one, stays hidden: reopening it would expose the root's whole contents (a coding run whose
     * parent is the checkout and whose model-chosen folder is {@code data}).
     */
    public static @Nullable Path beneath(String path, List<Path> hidden) {
        return beneath(canonical(path), hidden);
    }

    /** {@link #beneath(String, List)} for a path {@link #canonical} already gave, without touching the filesystem again. */
    public static @Nullable Path beneath(Path canonical, List<Path> hidden) {
        if (hidden.stream().anyMatch(r -> r.startsWith(canonical))) return null;
        return hidden.stream().anyMatch(canonical::startsWith) ? canonical : null;
    }

    /** {@code path} normalized without touching the filesystem, or null when it is not a valid path. */
    public static @Nullable Path lexical(String path) {
        try {
            return Path.of(path).normalize();
        } catch (InvalidPathException _) {
            return null;
        }
    }

    /**
     * {@code path}, absolute, spelled as its folders list it and no link in it followed, since macOS opens a name in another
     * letter case or Unicode form too; a missing tail is kept as written, and so is all of it where a folder cannot be listed.
     */
    public static Path spelled(Path path) {
        for (var p = path; p != null; p = p.getParent()) {
            try {
                return shownAtTheRoot(p.toRealPath(LinkOption.NOFOLLOW_LINKS).resolve(p.relativize(path)));
            } catch (NoSuchFileException _) {
                // Nothing lists this name yet: spell the folder above it.
            } catch (IOException _) {
                return path;
            }
        }
        return path;
    }

    /** {@link #canonical(Path)} of a path given as a string. */
    public static Path canonical(String path) {
        return canonical(Path.of(path));
    }

    /**
     * {@code path} made absolute with the symlinks in its existing prefix resolved; a missing tail is kept as written, and
     * so is all of it where a link cannot be followed, which {@link #resolved} tells apart.
     */
    public static Path canonical(Path path) {
        var abs = path.toAbsolutePath().normalize();
        try {
            var c = WorkspacePathGuard.canonicalize(abs);
            return c != null ? shownAtTheRoot(c) : abs;
        } catch (IOException _) {
            return abs;
        }
    }

    /** {@link #resolved(Path)} of a path given as a string. */
    public static @Nullable Path resolved(String path) {
        return resolved(Path.of(path));
    }

    /** {@link #canonical(Path)}, or null where a link in {@code path} cannot be followed, so nothing says where it leads. */
    public static @Nullable Path resolved(Path path) {
        try {
            var c = WorkspacePathGuard.canonicalize(path.toAbsolutePath().normalize());
            return c == null || c.startsWith(MAC_NO_FOLLOW) ? null : shownAtTheRoot(c);
        } catch (IOException _) {
            return null;
        }
    }

    /** {@code real}, a path with no link in it, by the one name every check compares: a folder of {@link #MAC_DATA_VOLUME} has two. */
    private static Path shownAtTheRoot(Path real) {
        for (var p = real; p != null && p.startsWith(MAC_DATA_VOLUME); p = p.getParent()) {
            if (Files.exists(p, LinkOption.NOFOLLOW_LINKS)) return isSameFile(p, atTheRoot(p)) ? atTheRoot(real) : real;
        }
        return real;
    }

    private static boolean isSameFile(Path a, Path b) {
        try {
            return Files.isSameFile(a, b);
        } catch (IOException _) {
            return false;
        }
    }

    private static Path atTheRoot(Path inDataVolume) {
        return Path.of("/").resolve(MAC_DATA_VOLUME.relativize(inDataVolume));
    }
}
