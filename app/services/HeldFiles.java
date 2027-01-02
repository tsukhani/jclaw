package services;

import org.jspecify.annotations.Nullable;
import utils.NoFollowWrite;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.SecureDirectoryStream;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributeView;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFileAttributeView;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * Reads and writes at a path that was judged before, such as {@link WorkspaceFiles#acquireInWorkspace} gives: the folder is
 * held open and reached through folders alone ({@link CodingRunFolders#held}), so a link that takes a place on the way after
 * the judgment fails the call rather than lead it elsewhere. The path must be the real one, since a link anywhere in it is
 * refused. Where this system cannot hold a folder open, the path is used as it is.
 */
public final class HeldFiles {

    private static final Set<OpenOption> READ = Set.of(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS);
    private static final Set<OpenOption> REPLACE = Set.of(StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING,
            StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
    private static final Set<OpenOption> EXTEND = Set.of(StandardOpenOption.CREATE, StandardOpenOption.APPEND,
            LinkOption.NOFOLLOW_LINKS);

    private HeldFiles() {}

    /** An entry of a folder; {@code folder} is true too for a link that leads to one. */
    public record Entry(String name, boolean folder) {}

    /** What is at {@code file}, a link there not followed, or null where nothing is. */
    public static @Nullable BasicFileAttributes attributes(Path file) throws IOException {
        if (folderIsMissing(file)) return null;
        try (var folder = CodingRunFolders.held(file.getParent())) {
            return folder == null ? Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS)
                    : folder.getFileAttributeView(file.getFileName(), BasicFileAttributeView.class,
                            LinkOption.NOFOLLOW_LINKS).readAttributes();
        } catch (NoSuchFileException _) {
            return null;
        }
    }

    /** @throws NoSuchFileException where nothing is at {@code file} */
    public static String readString(Path file) throws IOException {
        if (folderIsMissing(file)) throw new NoSuchFileException(file.toString());
        try (var folder = CodingRunFolders.held(file.getParent());
             var channel = folder == null ? Files.newByteChannel(file, READ)
                     : folder.newByteChannel(file.getFileName(), READ);
             var in = Channels.newInputStream(channel)) {
            // Fails on what is not UTF-8, as Files.readString does.
            return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(in.readAllBytes())).toString();
        }
    }

    /** Replaces what {@code file} holds, or makes it. */
    public static void write(Path file, String text) throws IOException {
        put(file, text, REPLACE);
    }

    /** Adds {@code text} at the end of {@code file}, or makes it, and returns its size then. */
    public static long append(Path file, String text) throws IOException {
        return put(file, text, EXTEND);
    }

    private static long put(Path file, String text, Set<OpenOption> how) throws IOException {
        NoFollowWrite.refuseSharedFile(file);
        try (var folder = CodingRunFolders.held(file.getParent());
             var channel = folder == null ? Files.newByteChannel(file, how)
                     : folder.newByteChannel(file.getFileName(), how)) {
            var bytes = ByteBuffer.wrap(text.getBytes(StandardCharsets.UTF_8));
            while (bytes.hasRemaining()) channel.write(bytes);
            return channel.size();
        }
    }

    public static void deleteIfExists(Path file) throws IOException {
        if (folderIsMissing(file)) return;
        try (var folder = CodingRunFolders.held(file.getParent())) {
            if (folder == null) Files.deleteIfExists(file);
            else folder.deleteFile(file.getFileName());
        } catch (NoSuchFileException _) {
            // Gone already.
        }
    }

    /**
     * Gives the file at {@code file} the name of {@code sibling}, a path in the same folder, in place of a file that has it.
     *
     * @throws NoSuchFileException where nothing is at {@code file}
     */
    public static void rename(Path file, Path sibling) throws IOException {
        try (var folder = CodingRunFolders.held(file.getParent())) {
            if (folder == null) Files.move(file, sibling, StandardCopyOption.ATOMIC_MOVE);
            else folder.move(file.getFileName(), folder, sibling.getFileName());
        }
    }

    /**
     * Makes {@code sibling}, a path in the same folder, an empty file that those may read, write and run who may do so with
     * {@code file}. Where the file system keeps no such permissions, it is a new file like any other.
     */
    public static void makeEmptyLike(Path file, Path sibling) throws IOException {
        write(sibling, "");
        try (var folder = CodingRunFolders.held(file.getParent())) {
            var wanted = permissions(folder, file);
            var made = permissions(folder, sibling);
            if (wanted == null || made == null) return;
            var permissions = wanted.readAttributes().permissions();
            // A file system that has one set for all its files can refuse even the same one.
            if (!permissions.equals(made.readAttributes().permissions())) made.setPermissions(permissions);
        }
    }

    private static @Nullable PosixFileAttributeView permissions(@Nullable SecureDirectoryStream<Path> folder, Path file) {
        return folder == null ? Files.getFileAttributeView(file, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS)
                : folder.getFileAttributeView(file.getFileName(), PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
    }

    /**
     * Makes the folder {@code file} is in where it is missing, with those above it.
     *
     * @return what it made, for a caller that may have to take it back, or null where the folder was there
     */
    public static CodingRunFolders.@Nullable Folder makeFolderFor(Path file) throws IOException {
        var folder = file.getParent();
        return folder == null || Files.isDirectory(folder, LinkOption.NOFOLLOW_LINKS) ? null : CodingRunFolders.openAt(folder);
    }

    /** What {@code folder} holds, in no order. */
    public static List<Entry> list(Path folder) throws IOException {
        try (var held = CodingRunFolders.held(folder)) {
            if (held == null) return listByPath(folder);
            return entries(held, name -> held.getFileAttributeView(name, BasicFileAttributeView.class));
        }
    }

    private static List<Entry> listByPath(Path folder) throws IOException {
        try (var entries = Files.newDirectoryStream(folder)) {
            return entries(entries, name -> Files.getFileAttributeView(folder.resolve(name), BasicFileAttributeView.class));
        }
    }

    @FunctionalInterface
    private interface Views {
        BasicFileAttributeView of(Path name);
    }

    private static List<Entry> entries(DirectoryStream<Path> folder, Views views) throws IOException {
        var entries = new ArrayList<Entry>();
        try {
            for (var path : folder) {
                var name = path.getFileName();
                entries.add(new Entry(name.toString(), isFolder(views.of(name))));
            }
        } catch (DirectoryIteratorException e) {
            throw e.getCause();
        }
        return entries;
    }

    private static boolean isFolder(BasicFileAttributeView view) {
        try {
            return view.readAttributes().isDirectory();
        } catch (IOException _) {
            // Gone meanwhile, or a link that leads nowhere.
            return false;
        }
    }

    /** Looked up by path, which can only make a call that would fail say that nothing is there. */
    private static boolean folderIsMissing(Path file) {
        var folder = file.getParent();
        return folder != null && !Files.exists(folder, LinkOption.NOFOLLOW_LINKS);
    }
}
