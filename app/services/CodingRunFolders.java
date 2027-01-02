package services;

import com.google.errorprone.annotations.MustBeClosed;
import mcp.LoosenedServerPrograms;
import org.jspecify.annotations.Nullable;
import tools.HarnessSandbox;
import tools.ShellExecTool;
import tools.SubagentSpawnTool;
import utils.RetryScheduler;
import utils.SandboxHiddenRoots;
import utils.WorkspacePathGuard;

import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.NotDirectoryException;
import java.nio.file.Path;
import java.nio.file.SecureDirectoryStream;
import java.nio.file.attribute.BasicFileAttributeView;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.stream.Stream;

/**
 * Where a coding-harness run works: one folder per run, under a parent directory. The parent is
 * the operator's {@code subagent.acp.workdir}, else {@code <workspace>/<agent>/coding}. A run gets
 * a new folder named from its task unless the spawn names one, which is how a chat continues in
 * a project.
 */
public final class CodingRunFolders {

    private static final int MAX_NAME = 100;
    private static final String DRAFT_PREFIX = ".jclaw-new-";
    private static final int STRAY_LOOKS = 1000;
    /** Deeper than npm nests packages; each level holds a folder open. */
    private static final int CACHE_DEPTH = 64;
    /** A tool server can outlive its harness by a moment and write in its cache again. */
    private static final int CACHE_TRIES = 4;
    private static final long CACHE_RETRY_MS = 3_000;
    /** Held from the look for a name to the rename that takes it, which would replace another run's empty folder. */
    private static final Lock TAKING_A_NAME = new ReentrantLock();

    private CodingRunFolders() {}

    /**
     * One run's folder.
     *
     * @param dir      its real path
     * @param existing whether it was there before the run
     * @param made     the folders {@link #open} made for the run and can tell from any other, the deepest first
     */
    public record Folder(Path dir, boolean existing, List<Made> made) {

        /**
         * Removes the folders made for the run, for one refused before it could start, up to the first that holds something
         * by now. True when the run's own is gone.
         */
        public boolean removeMade() {
            removeEmpty(made);
            return !existing && !Files.exists(dir, LinkOption.NOFOLLOW_LINKS);
        }
    }

    /** A folder {@link #open} made, with the key that tells it from another one moved or linked to its path since. */
    public record Made(Path path, Object key) {

        private boolean removeEmpty() {
            try (var above = openedAbove(path)) {
                return above != null && removeEmptyFrom(above);
            } catch (IOException _) {
                return false;
            }
        }

        /**
         * Never by path, which may lead behind a link by the time it is looked up again, to a file of the same name.
         * {@code deleteDirectory} takes nothing but an empty folder.
         */
        private boolean removeEmptyFrom(SecureDirectoryStream<Path> above) {
            var name = path.getFileName();
            var entry = entry(above, name);
            if (entry == null || !key.equals(entry.fileKey())) return false;
            try {
                above.deleteDirectory(name);
                return true;
            } catch (IOException _) {
                // It holds something by now, or is gone.
                return false;
            }
        }
    }

    /**
     * Where run {@code runId}'s package runners keep their caches in its folder {@code dir}, about 200 MB for four npm tool
     * servers. Named for the run, so {@link #removeRunCaches} never takes a project's own cache or one another run in that
     * folder is using (JF-1854).
     */
    public static Path runCaches(Path dir, Long runId) {
        return dir.resolve(".cache").resolve("jclaw-run-" + runId);
    }

    /**
     * What run {@code runId}'s package runners in {@code dir} write while the operator's own caches are locked: its caches
     * in {@link #runCaches}, and uv's tools and Pythons in {@code dir} itself, where they stay. The environment uv makes for
     * a project is links to its Python, so it breaks without that.
     */
    public static Map<String, String> runnerFiles(Path dir, Long runId) {
        var files = new LinkedHashMap<>(ShellExecTool.fencedRunnerFiles(dir));
        files.putAll(ShellExecTool.confinedCaches(runCaches(dir, runId)));
        return files;
    }

    /** Removes {@link #runCaches} once the run has ended, without holding up the caller. */
    public static void removeRunCaches(Path dir, Long runId) {
        removeSoon(dir, List.of(runCaches(dir, runId)), CACHE_TRIES);
    }

    /**
     * Removes what earlier runs left in {@code dir} beside the app they built: the caches runs kept there before each had
     * {@link #runCaches}, and the logs their tool servers wrote where they were started. Anything else stays.
     */
    public static void removeLeftovers(Path dir) {
        var caches = new ArrayList<Path>();
        ShellExecTool.confinedCaches(dir).forEach((setting, folder) -> {
            // The folder that holds the others, where a project may keep caches of its own.
            if (!setting.equals("XDG_CACHE_HOME")) caches.add(Path.of(folder));
        });
        removeSoon(dir, caches, CACHE_TRIES);
        try (var held = held(dir)) {
            if (held == null) return;
            for (var found : held) {
                var name = found.getFileName();
                var entry = entry(held, name);
                if (entry != null && entry.isRegularFile() && isLog(name)
                        && !LoosenedServerPrograms.refusesWrite(dir.resolve(name))) {
                    held.deleteFile(name);
                }
            }
        } catch (IOException | DirectoryIteratorException _) {
            // A log left behind costs nothing, and the next install tries again.
        }
    }

    public static boolean isLog(Path file) {
        return file.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".log");
    }

    private static void removeSoon(Path dir, List<Path> folders, int tries) {
        var there = folders.stream().filter(f -> Files.isDirectory(f, LinkOption.NOFOLLOW_LINKS)).toList();
        if (there.isEmpty()) return;
        Thread.ofVirtual().name("coding-run-caches").start(() -> there.forEach(folder -> removeOrRetry(dir, folder, tries)));
    }

    private static void removeOrRetry(Path dir, Path folder, int tries) {
        // An agent's call leads here, and its own commands may not replace what such a server starts either.
        if (LoosenedServerPrograms.refusesReplacing(folder)) return;
        try {
            if (removeCache(dir, folder)) return;
            if (tries == 1) throw new IOException("something in " + folder + " stays or is still written");
            RetryScheduler.schedule(() -> {
                removeSoon(dir, List.of(folder), tries - 1);
                return null;
            }, CACHE_RETRY_MS);
        } catch (IOException e) {
            EventLogger.warn(SubagentSpawnTool.SUBAGENT_CHANNEL,
                    "The download cache of a coding run in %s was not deleted: %s".formatted(dir, e.getMessage()));
        }
    }

    /**
     * Removes {@code folder}, and then each folder between it and {@code dir} that is left empty. False when some of it is
     * left.
     *
     * @throws IOException when a link is on the way to it, which no later try would follow either
     */
    private static boolean removeCache(Path dir, Path folder) throws IOException {
        try (var above = held(folder.getParent())) {
            if (above == null || !HarnessSandbox.removeFolder(above, folder.getFileName(), CACHE_DEPTH)) return false;
        }
        for (var p = folder.getParent(); p != null && !p.equals(dir); p = p.getParent()) {
            try (var above = held(p.getParent())) {
                if (above != null) above.deleteDirectory(p.getFileName());
            } catch (IOException _) {
                // It holds something else, or another run that ended just now removed it.
                break;
            }
        }
        return true;
    }

    /** Why {@code value} cannot be the parent directory, or {@code null} when it can; blank means the default. */
    public static @Nullable String parentRejection(String value) {
        var v = value.strip();
        if (v.isEmpty()) return null;
        Path dir;
        try {
            dir = expand(v);
        } catch (InvalidPathException _) {
            return SubagentSpawnTool.ACP_WORKDIR_KEY + " is not a usable path.";
        }
        if (!dir.isAbsolute()) {
            // A relative path would resolve against the server's own directory.
            return SubagentSpawnTool.ACP_WORKDIR_KEY + " must be an absolute path or start with ~/; blank means "
                    + "each agent's own workspace.";
        }
        if (Files.exists(dir) && !Files.isDirectory(dir)) {
            return SubagentSpawnTool.ACP_WORKDIR_KEY + " names a file, not a directory.";
        }
        return null;
    }

    /**
     * The parent directory for {@code agentName}'s runs, or {@code null} when nothing names one. A link at the agent's
     * workspace is followed wherever it leads, since a run judges its folder itself before it starts (JF-1567).
     */
    public static @Nullable Path parent(@Nullable String agentName) {
        var configured = configuredParent();
        if (configured != null) return configured;
        return agentName == null ? null : WorkspaceFiles.followedWorkspacePath(agentName).resolve("coding");
    }

    private static @Nullable Path configuredParent() {
        var configured = ConfigService.get(SubagentSpawnTool.ACP_WORKDIR_KEY);
        return configured == null || configured.isBlank() ? null : expand(configured.strip());
    }

    /**
     * The path that names {@code dir}, the folder {@link #open} gave a run of {@code agentName}'s for {@code name}, with no
     * link followed: {@link #parent} follows one at the agent's workspace, and {@code open} any on the way to a named folder.
     */
    public static Path asNamed(@Nullable String agentName, @Nullable String name, Path dir) {
        var parent = configuredParent();
        if (parent == null) {
            if (agentName == null) return dir;
            parent = WorkspaceFiles.workspacePathAsNamed(agentName).resolve("coding");
        }
        return parent.resolve(name == null ? dir.getFileName().toString() : name);
    }

    /** Why {@code name} cannot name a run's folder, or {@code null} when it can. */
    public static @Nullable String nameRejection(String name) {
        var n = name.strip();
        var isPath = n.indexOf('/') >= 0 || n.indexOf('\\') >= 0 || n.indexOf('\0') >= 0;
        if (n.isEmpty() || n.length() > MAX_NAME || n.equals(".") || n.equals("..") || n.startsWith("~") || isPath) {
            return "'folder' must be one folder name of at most " + MAX_NAME + " characters, not a path.";
        }
        return null;
    }

    /**
     * Create and return one run's folder under {@code parent}: the named one, reused when it is
     * already there, else a new one named from the task. A new folder never takes an existing
     * name — collisions get -2, -3, … — so two runs' files do not interleave unless asked to.
     *
     * @throws IOException when the folder cannot be created, or {@code name} resolves outside
     *                     {@code parent} (through a symlink, say)
     */
    public static Folder open(Path parent, String task, @Nullable String name) throws IOException {
        return open(parent, task, name, _ -> {});
    }

    /**
     * {@link #open(Path, String, String)} once {@code judge} has let the folder pass, whose exception leaves nothing made.
     * Links are followed once, before that, and the folder is made at the path that was judged: a link changed in between
     * leads it nowhere else (JF-1545).
     *
     * @param judge given the folder's real path, where it may not exist yet
     */
    public static Folder open(Path parent, String task, @Nullable String name, Consumer<Path> judge) throws IOException {
        var real = SandboxHiddenRoots.resolved(parent);
        if (real == null) throw new IOException("a link on the way to " + parent + " cannot be followed");
        if (name != null && !name.isBlank()) {
            var dir = WorkspacePathGuard.resolveContained(real, name.strip());
            if (dir == null) throw new IOException("'" + name.strip() + "' does not resolve inside " + parent);
            judge.accept(dir);
            return openAt(dir);
        }
        while (true) {
            var dir = real.resolve(newName(real, task));
            judge.accept(dir);
            var folder = openAt(dir);
            if (!folder.existing()) return folder;
            // Another run took the name while this one was judged.
        }
    }

    private static String newName(Path parent, String task) {
        var slug = SubagentSpawnTool.codingSlug(task);
        var name = slug;
        for (int n = 2; Files.exists(parent.resolve(name), LinkOption.NOFOLLOW_LINKS); n++) {
            name = slug + "-" + n;
        }
        return name;
    }

    /** The folder at {@code dir}, a path with no link in it, made with those missing above it where it is not there. */
    static Folder openAt(Path dir) throws IOException {
        var missing = new ArrayDeque<Path>();
        for (var p = dir; p != null && !Files.exists(p, LinkOption.NOFOLLOW_LINKS); p = p.getParent()) missing.push(p);
        var made = new ArrayList<Made>();
        var existing = true;
        try {
            for (var p : missing) existing = !makes(p, made);
            if (!Files.isDirectory(dir)) throw new IOException(notAFolder(dir));
            requireNoLinkTo(dir);
            return new Folder(dir, existing, List.copyOf(made));
        } catch (IOException e) {
            removeEmpty(made);
            throw e;
        }
    }

    private static void removeEmpty(List<Made> deepestFirst) {
        for (var folder : deepestFirst) {
            if (!folder.removeEmpty()) return;
        }
    }

    /**
     * Makes {@code folder} and adds it to {@code made}, or returns false where its name is taken. It is made under a name
     * nothing else has and takes its own only in the folder above, held open: made by its path behind a link put on the way
     * meanwhile, it could be a name that means something there, and could not be told from a folder that was there before.
     */
    private static boolean makes(Path folder, List<Made> made) throws IOException {
        try (var above = held(folder.getParent())) {
            if (above == null) return makes(folder);
            var draft = folder.resolveSibling(DRAFT_PREFIX + UUID.randomUUID());
            try {
                Files.createDirectory(draft);
            } catch (FileSystemException e) {
                throw refused("write in", Objects.requireNonNull(folder.getParent()), e);
            }
            var landed = entry(above, draft.getFileName());
            if (landed == null || landed.fileKey() == null) {
                removeStray(draft);
                throw linkPutOnTheWayTo(folder);
            }
            var named = false;
            try {
                named = takesName(above, draft.getFileName(), folder.getFileName());
            } finally {
                if (!named) new Made(draft, landed.fileKey()).removeEmptyFrom(above);
            }
            if (named) made.addFirst(new Made(folder, landed.fileKey()));
            return named;
        }
    }

    /** Where no folder can be held open. Nothing made here joins a run's {@link Folder#made}, so nothing removes it. */
    private static boolean makes(Path folder) throws IOException {
        try {
            Files.createDirectory(folder);
            return true;
        } catch (FileAlreadyExistsException _) {
            return false;
        }
    }

    /** Gives {@code draft} in {@code above} its {@code name}, or returns false where something has that name. */
    private static boolean takesName(SecureDirectoryStream<Path> above, Path draft, Path name) throws IOException {
        TAKING_A_NAME.lock();
        try {
            if (entry(above, name) != null) return false;
            above.move(draft, above, name);
            return true;
        } finally {
            TAKING_A_NAME.unlock();
        }
    }

    /** Looks for {@code draft} wherever its path leads now, again and again since a link on the way may keep changing. */
    private static void removeStray(Path draft) {
        for (int n = 0; n < STRAY_LOOKS; n++) {
            try (var above = openedAbove(draft)) {
                if (above != null && entry(above, draft.getFileName()) != null) {
                    above.deleteDirectory(draft.getFileName());
                    return;
                }
            } catch (IOException _) {
                // The way there was changing.
            }
        }
    }

    private static void requireNoLinkTo(Path folder) throws IOException {
        try (var _ = held(folder)) {
            // Held at all, it was reached with no link.
        }
    }

    private static IOException linkPutOnTheWayTo(Path folder) {
        return new IOException("a link was put on the way to " + folder + " while the folder was opened");
    }

    /** {@code e} in words that name {@code folder}: the path it carries itself is one JClaw made up. */
    private static IOException refused(String use, Path folder, FileSystemException e) {
        return new IOException(switch (e) {
            case AccessDeniedException _ -> "JClaw may not %s the folder %s".formatted(use, folder);
            case NotDirectoryException _ -> notAFolder(folder);
            default -> "JClaw could not %s the folder %s: %s".formatted(use, folder, Objects.requireNonNullElse(e.getReason(), "it is gone"));
        }, e);
    }

    private static String notAFolder(Path path) {
        return path + " is not a folder";
    }

    /**
     * {@code folder} held open, so that what is done in it is done there wherever its path leads by then, and reached
     * through folders alone: resolving its path looks up one name after another, between which a link can come and go. The
     * way starts at the first folder JClaw's user could change, so one above that it may only pass through, as some systems
     * keep {@code /home}, is not opened. Null where this system cannot hold a folder open.
     *
     * @throws IOException when a link is on the way, or a folder there cannot be read
     */
    @MustBeClosed
    static @Nullable SecureDirectoryStream<Path> held(@Nullable Path folder) throws IOException {
        if (folder == null) return null;
        var parent = folder.getParent();
        if (parent == null || !couldChangeWayTo(parent)) return opened(folder, null);
        try (var above = held(parent)) {
            return above == null ? null : opened(folder, above);
        }
    }

    /**
     * Whether a process of JClaw's user, as an agent's command is, could put a link in {@code folder} or on the way to it;
     * true where nothing says which user that is.
     */
    private static boolean couldChangeWayTo(Path folder) {
        return HarnessSandbox.uid() < 0 || Stream.iterate(folder, Objects::nonNull, Path::getParent).anyMatch(p -> {
            var entry = entry(p);
            return entry == null || !entry.isDirectory() || HarnessSandbox.couldWrite(p, HarnessSandbox.uid());
        });
    }

    /** {@code folder} opened by its name in {@code above}, or by its path where that is null, as {@link #held} gives it. */
    @MustBeClosed
    @SuppressWarnings("StreamResourceLeak") // reachedByNoLink returns it open for the caller to close, or closes it.
    private static @Nullable SecureDirectoryStream<Path> opened(Path folder, @Nullable SecureDirectoryStream<Path> above)
            throws IOException {
        var entry = above == null ? entry(folder) : entry(above, folder.getFileName());
        // Refused for what it is, whether or not what it leads to can be read.
        if (entry != null && entry.isSymbolicLink()) throw linkPutOnTheWayTo(folder);
        try {
            return reachedByNoLink(above == null ? Files.newDirectoryStream(folder.resolve("."))
                    : above.newDirectoryStream(folder.getFileName().resolve(".")), entry, folder);
        } catch (FileSystemException e) {
            throw refused("read", folder, e);
        }
    }

    /**
     * {@code opened}, whose path is {@code folder}, where {@code entry}, what that path names, is the same folder and no
     * link; null where this system cannot hold it open.
     */
    @MustBeClosed
    private static @Nullable SecureDirectoryStream<Path> reachedByNoLink(DirectoryStream<Path> opened,
                                                                         @Nullable BasicFileAttributes entry, Path folder) throws IOException {
        var held = false;
        try {
            if (!(opened instanceof SecureDirectoryStream<Path> secure)) return null;
            var key = secure.getFileAttributeView(BasicFileAttributeView.class).readAttributes().fileKey();
            held = key != null && entry != null && entry.isDirectory() && key.equals(entry.fileKey());
            if (!held) throw linkPutOnTheWayTo(folder);
            return secure;
        } finally {
            if (!held) opened.close();
        }
    }

    /**
     * The folder {@code entry} is in, wherever its path leads now, held open, or null where this system cannot hold one.
     * Opened with a {@code /.} at its end, which fails at once on a FIFO, whose own open waits for a writer.
     */
    @MustBeClosed
    @SuppressWarnings("StreamResourceLeak") // Returned open for the caller to close, or closed here.
    private static @Nullable SecureDirectoryStream<Path> openedAbove(Path entry) throws IOException {
        var stream = Files.newDirectoryStream(entry.resolveSibling("."));
        if (stream instanceof SecureDirectoryStream<Path> secure) return secure;
        stream.close();
        return null;
    }

    /** What {@code path} names, a link at its end not followed, or null where it names nothing. */
    private static @Nullable BasicFileAttributes entry(Path path) {
        try {
            return Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        } catch (IOException _) {
            return null;
        }
    }

    /** What {@code above} holds at {@code name}, a link not followed, or null where it holds nothing there. */
    private static @Nullable BasicFileAttributes entry(SecureDirectoryStream<Path> above, Path name) {
        try {
            return above.getFileAttributeView(name, BasicFileAttributeView.class, LinkOption.NOFOLLOW_LINKS).readAttributes();
        } catch (IOException _) {
            return null;
        }
    }

    private static Path expand(String value) {
        return expand(value, Path.of(System.getProperty("user.home")));
    }

    /** {@code value} with a leading {@code ~} or {@code ~/} read as {@code home}. Public for the default-package test. */
    public static Path expand(String value, Path home) {
        if (value.equals("~")) return home;
        return value.startsWith("~/") ? home.resolve(value.substring(2)) : Path.of(value);
    }
}
