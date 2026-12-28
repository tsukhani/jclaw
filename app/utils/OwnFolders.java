package utils;

import agents.SkillLoader;
import org.jspecify.annotations.Nullable;
import play.Play;
import services.WorkspaceFiles;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.stream.Stream;

/**
 * Where the folders JClaw runs from and keeps its own files in are, each link to one followed once (JF-1611). An operator may
 * name such a folder by a path with a link in it. A mount keeps in place the folder a link leads to and never the link, so on
 * Linux a sandbox that leaves the rest of the disk writable leaves the link so too. JClaw and every sandbox it builds therefore
 * go on using the folder the link led to when JClaw started, or first read a path set since.
 */
public final class OwnFolders {

    /** The install as the operator names it, given by {@code jclaw.sh} where that leads through a link to the real folder. */
    private static final String INSTALL_PATH_PROPERTY = "jclaw.install.path";

    private static final ConcurrentMap<Path, Path> FOUND = new ConcurrentHashMap<>();

    private OwnFolders() {}

    /** The folder {@code named} led to first, or {@code named} as it is where no link lies on the way. */
    public static Path at(Path named) {
        var found = real(named);
        return found.equals(named.toAbsolutePath().normalize()) ? named : found;
    }

    /**
     * {@link #at} by its real path. The link is followed again only once that folder is gone and the link leads to another, as
     * after the operator moved it: no command moves or removes a folder its sandbox covers. One it leaves alone, as a backup
     * folder in the workspaces, opens nothing wherever its name leads since ({@link SandboxHiddenRoots#backupsNamedInASecretFolder}).
     */
    public static Path real(Path named) {
        return FOUND.compute(named.toAbsolutePath().normalize(), (path, found) -> {
            if (found != null && isInPlace(found)) return found;
            var now = SandboxHiddenRoots.canonical(path);
            return found == null || Files.isDirectory(now) ? now : found;
        });
    }

    /** Whether {@code found} is where it was. One JClaw cannot look at is not gone, though a link to it may have changed since. */
    private static boolean isInPlace(Path found) {
        try {
            return isThere(found) && SandboxHiddenRoots.canonical(found).equals(found);
        } catch (IOException _) {
            return true;
        }
    }

    /**
     * Whether {@code folder} is there, for a caller that must not take one JClaw cannot look at for one that is missing, as
     * {@link Files#isDirectory} does.
     *
     * @throws IOException where JClaw cannot tell
     */
    public static boolean isThere(Path folder) throws IOException {
        try {
            return Files.readAttributes(folder, BasicFileAttributes.class).isDirectory();
        } catch (NoSuchFileException _) {
            return false;
        }
    }

    /**
     * The folders JClaw's program runs from, by their real paths: its application folder, the Play framework, which a bundle
     * keeps inside that one, and the Gradle cache a restart loads its jars from.
     */
    public static List<Path> program() {
        return program(Play.applicationPath.toPath()).map(OwnFolders::real).toList();
    }

    /** {@link #program} by the paths the operator names them by, no link followed. */
    public static List<Path> programAsNamed() {
        return program(installAsNamed()).toList();
    }

    private static Stream<Path> program(Path install) {
        var folders = new ArrayList<Path>();
        folders.add(install);
        if (Play.frameworkPath != null) folders.add(Play.frameworkPath.toPath());
        var home = System.getProperty("user.home", "");
        if (!home.isBlank()) folders.add(Path.of(home, ".gradle").normalize());
        return folders.stream();
    }

    /** JClaw's application folder by the path the operator started it at. */
    static Path installAsNamed() {
        var named = System.getProperty(INSTALL_PATH_PROPERTY);
        return named == null ? Play.applicationPath.toPath() : Path.of(named);
    }

    /** Every folder of JClaw's own and the shared skills, by the paths they are named by, no link followed. */
    public static List<Path> allAsNamed() {
        return Stream.of(programAsNamed(), List.of(WorkspaceFiles.workspaceRootAsNamed(), SkillLoader.globalSkillsPathAsNamed()),
                SandboxHiddenRoots.confinedAsNamed()).flatMap(List::stream).distinct().toList();
    }

    /**
     * Why JClaw does not hand over to a new start of itself, or null when it may: that start would follow, and run or trust,
     * a link that has changed since this one did.
     */
    public static @Nullable String changedLink() {
        for (var named : allAsNamed()) {
            var found = real(named);
            var now = SandboxHiddenRoots.canonical(named);
            if (now.equals(found)) continue;
            return ("%1$s led to %2$s when JClaw started and leads to %3$s now. JClaw still uses %2$s, and neither restarts nor"
                    + " upgrades itself until you settle this. If you changed the link, run jclaw.sh restart in a terminal, and"
                    + " JClaw uses the new folder. If you did not, point the link at %2$s again.").formatted(named, found, now);
        }
        return null;
    }
}
