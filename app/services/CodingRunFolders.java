package services;

import org.jspecify.annotations.Nullable;
import tools.SubagentSpawnTool;
import utils.SandboxHiddenRoots;
import utils.WorkspacePathGuard;

import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * Where a coding-harness run works: one folder per run, under a parent directory. The parent is
 * the operator's {@code subagent.acp.workdir}, else {@code <workspace>/<agent>/coding}. A run gets
 * a new folder named from its task unless the spawn names one, which is how a chat continues in
 * a project.
 */
public final class CodingRunFolders {

    private static final int MAX_NAME = 100;

    private CodingRunFolders() {}

    /**
     * One run's folder.
     *
     * @param dir      its real path
     * @param existing whether it was there before the run
     * @param made     the folders {@link #open} made for the run, the deepest first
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
    public record Made(Path path, @Nullable Object key) {

        private static Made at(Path path) throws IOException {
            var real = path.toRealPath();
            return new Made(real, Files.readAttributes(real, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).fileKey());
        }

        private boolean removeEmpty() {
            try {
                var now = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (!now.isDirectory() || !Objects.equals(key, now.fileKey())) return false;
                Files.delete(path);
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
            for (var p : missing) {
                existing = !makes(p);
                if (!existing) made.addFirst(Made.at(p));
            }
            if (!Files.isDirectory(dir)) throw new FileAlreadyExistsException(dir.toString());
            var real = dir.toRealPath();
            // On macOS spelled() lists each folder on the way, so ask it only where the two differ.
            if (!real.equals(dir) && !real.equals(SandboxHiddenRoots.spelled(dir))) {
                throw new IOException("a link was put on the way to " + dir + " while the folder was opened");
            }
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

    private static boolean makes(Path folder) throws IOException {
        try {
            Files.createDirectory(folder);
            return true;
        } catch (FileAlreadyExistsException _) {
            return false;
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
