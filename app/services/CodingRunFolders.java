package services;

import com.google.errorprone.annotations.MustBeClosed;
import org.jspecify.annotations.Nullable;
import tools.SubagentSpawnTool;
import utils.SandboxHiddenRoots;
import utils.WorkspacePathGuard;

import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SecureDirectoryStream;
import java.nio.file.attribute.BasicFileAttributeView;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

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

    /** The parent directory for {@code agentName}'s runs, or {@code null} when nothing names one. */
    public static @Nullable Path parent(@Nullable String agentName) {
        var configured = configuredParent();
        if (configured != null) return configured;
        return agentName == null ? null : AgentService.workspacePath(agentName).resolve("coding");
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
    private static Folder openAt(Path dir) throws IOException {
        var missing = new ArrayDeque<Path>();
        for (var p = dir; p != null && !Files.exists(p, LinkOption.NOFOLLOW_LINKS); p = p.getParent()) missing.push(p);
        var made = new ArrayList<Made>();
        var existing = true;
        try {
            for (var p : missing) existing = !makes(p, made);
            if (!Files.isDirectory(dir)) throw new FileAlreadyExistsException(dir.toString());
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
            Files.createDirectory(draft);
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

    /**
     * {@code folder} held open, so that what is done in it is done there wherever its path leads by then, and reached from
     * the root through folders alone: resolving its path looks up one name after another, between which a link can come and
     * go. Null where this system cannot hold a folder open.
     *
     * @throws IOException when a link is on the way
     */
    @MustBeClosed
    private static @Nullable SecureDirectoryStream<Path> held(@Nullable Path folder) throws IOException {
        if (folder == null) return null;
        var parent = folder.getParent();
        if (parent != null) {
            try (var above = held(parent)) {
                if (above == null) return null;
                var name = folder.getFileName();
                return reachedByNoLink(above.newDirectoryStream(name.resolve(".")), entry(above, name), folder);
            } catch (AccessDeniedException _) {
                // A folder above may be passed through but not read, as some systems keep /home: start below it.
            }
        }
        return reachedByNoLink(Files.newDirectoryStream(folder.resolve(".")), entry(folder), folder);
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
