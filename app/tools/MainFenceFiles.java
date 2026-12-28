package tools;

import play.Play;
import utils.OwnFolders;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;
import java.util.regex.Pattern;

/**
 * The files the Main Agent's Linux fence starts from ({@link MainFenceSignalFilter}, {@link MainFenceLandlock}), and a
 * confined run's filter, kept under {@code data/}, which every sandbox hides, so no command can put another in one's place
 * for the next command.
 */
final class MainFenceFiles {

    private MainFenceFiles() {}

    /** The folder the files are kept in: {@code data/} where JClaw found it first, which is the one a sandbox hides. */
    static Path folder() {
        return OwnFolders.real(Play.applicationPath.toPath().resolve("data"));
    }

    /**
     * {@code <prefix><pid><suffix>} in {@code dir}, holding {@code content}. The file is named by this JVM's pid, so
     * another JVM started from the same folder, a test JVM or a second JClaw, writes its own, and the one left by a JVM
     * no longer running is removed when this one is written. It is rewritten only when it differs, and through a rename,
     * so a fence starting meanwhile reads the old content or the new one whole.
     *
     * @throws IOException when the file cannot be read or written
     */
    static Path keep(Path dir, String prefix, String suffix, byte[] content) throws IOException {
        var file = dir.resolve(prefix + ProcessHandle.current().pid() + suffix);
        if (Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) && Arrays.equals(Files.readAllBytes(file), content)) {
            return file;
        }
        Files.createDirectories(dir);
        removeLeftovers(dir, prefix, suffix);
        var written = Files.createTempFile(dir, file.getFileName() + ".", ".tmp");
        try {
            Files.write(written, content);
            Files.move(written, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(written);
        }
        return file;
    }

    /** Removes the files of that name, and copies being written, of every pid no process holds now. */
    private static void removeLeftovers(Path dir, String prefix, String suffix) throws IOException {
        var own = Pattern.compile(Pattern.quote(prefix) + "(\\d+)" + Pattern.quote(suffix) + "(?:\\..+\\.tmp)?");
        try (var entries = Files.list(dir)) {
            for (var entry : (Iterable<Path>) entries::iterator) {
                var matched = own.matcher(entry.getFileName().toString());
                if (matched.matches() && ProcessHandle.of(Long.parseLong(matched.group(1))).isEmpty()) {
                    Files.deleteIfExists(entry);
                }
            }
        }
    }
}
