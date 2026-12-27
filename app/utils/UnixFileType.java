package utils;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;

/**
 * A path's own file type from {@code st_mode}'s type bits, a link not followed. NIO's {@code isOther()} cannot tell a
 * Unix socket from a FIFO or a device.
 */
public enum UnixFileType {
    SOCKET,
    SYMBOLIC_LINK,
    /** Any other type: a regular file, a folder, a FIFO, a device. */
    OTHER;

    private static final int TYPE_BITS = 0_170000;
    private static final int S_IFSOCK = 0_140000;
    private static final int S_IFLNK = 0_120000;

    /**
     * @throws java.nio.file.NoSuchFileException when nothing is at {@code path}
     * @throws UnsupportedOperationException      on a file system without the {@code unix} attribute view
     */
    public static UnixFileType of(Path path) throws IOException {
        return switch ((Integer) Files.getAttribute(path, "unix:mode", LinkOption.NOFOLLOW_LINKS) & TYPE_BITS) {
            case S_IFSOCK -> SOCKET;
            case S_IFLNK -> SYMBOLIC_LINK;
            default -> OTHER;
        };
    }
}
