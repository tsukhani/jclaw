package utils;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/**
 * Writes that refuse a symbolic link at the file's own name ({@code O_NOFOLLOW}), and a file another name shares, a
 * hard link. An agent tool checks the canonical target of a path the model picks and then writes it; a link a fenced
 * command put at that name, or at a name a tool writes without asking, would carry the write to another file, such as
 * a program a loosened MCP server starts (JF-731). The hard link is refused as {@link WorkspacePathGuard#acquireContained}
 * refuses one, by path just before the open, since Java cannot read the link count of an open file. A link among the
 * folders above is not refused here.
 */
public final class NoFollowWrite {

    private NoFollowWrite() {}

    public static void write(Path file, byte[] bytes) throws IOException {
        refuseSharedFile(file);
        Files.write(file, bytes, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING,
                StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
    }

    public static void writeString(Path file, String text) throws IOException {
        write(file, text.getBytes(StandardCharsets.UTF_8));
    }

    public static void append(Path file, String text) throws IOException {
        refuseSharedFile(file);
        Files.write(file, text.getBytes(StandardCharsets.UTF_8), StandardOpenOption.CREATE, StandardOpenOption.APPEND,
                StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
    }

    public static OutputStream newOutputStream(Path file) throws IOException {
        refuseSharedFile(file);
        return Files.newOutputStream(file, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING,
                StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
    }

    /** @throws FileSystemException where {@code file} is a regular file that another name shares */
    public static void refuseSharedFile(Path file) throws IOException {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return;
        try {
            if (Files.getAttribute(file, "unix:nlink", LinkOption.NOFOLLOW_LINKS) instanceof Number n && n.intValue() > 1) {
                throw new FileSystemException(file.toString(), null,
                        "another name shares this file (a hard link), so writing it would change that file too");
            }
        } catch (UnsupportedOperationException _) {
            // No unix:nlink on this file system, as WorkspacePathGuard degrades.
        }
    }
}
