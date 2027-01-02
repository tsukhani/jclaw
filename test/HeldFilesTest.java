import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import services.HeldFiles;
import services.HeldFiles.Entry;

import java.io.IOException;
import java.nio.charset.MalformedInputException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

class HeldFilesTest extends UnitTest {

    /** Of 201 characters each, past the 4,096 a path may have on Linux and the 1,024 on a Mac. */
    private static final int LEVELS = 24;

    private LinkedWorkspaceFixture links;
    private Path folder;
    private Path elsewhere;

    @BeforeEach
    void setup() throws IOException {
        links = new LinkedWorkspaceFixture();
        folder = links.folderIn("tmp/test-held-files");
        elsewhere = links.folderIn("tmp/test-held-files");
        Files.writeString(elsewhere.resolve("theirs.txt"), "theirs");
    }

    @AfterEach
    void cleanUp() throws IOException {
        links.close();
    }

    @Test
    void aFileIsWrittenReadExtendedAndDeleted() throws IOException {
        var file = folder.resolve("a.txt");

        HeldFiles.write(file, "long first text é");
        HeldFiles.write(file, "é");
        assertEquals("é", HeldFiles.readString(file));
        assertEquals(4, HeldFiles.append(file, "ab"));
        assertEquals("éab", Files.readString(file));
        assertEquals(4, Objects.requireNonNull(HeldFiles.attributes(file)).size());

        HeldFiles.deleteIfExists(file);
        HeldFiles.deleteIfExists(file);
        assertNull(HeldFiles.attributes(file));
        assertEquals(2, HeldFiles.append(file, "ab"), "append makes a missing file");
    }

    @Test
    void whatIsNotThereIsMissingWhetherItsFolderIsOrNot() throws IOException {
        for (var file : List.of(folder.resolve("none.txt"), folder.resolve("none/deep/none.txt"))) {
            assertNull(HeldFiles.attributes(file));
            assertThrows(NoSuchFileException.class, () -> HeldFiles.readString(file));
            HeldFiles.deleteIfExists(file);
        }
        assertEquals(Set.of(), Set.copyOf(HeldFiles.list(folder)));
    }

    @Test
    void theFoldersAFileNeedsAreMadeOnceAndNoDraftStays() throws IOException {
        var file = folder.resolve("one/two/a.txt");

        HeldFiles.makeFolderFor(file);
        HeldFiles.write(file, "a");
        HeldFiles.makeFolderFor(file);

        assertEquals("a", HeldFiles.readString(file));
        assertEquals(List.of(folder, folder.resolve("one"), folder.resolve("one/two"), file),
                LinkedWorkspaceFixture.filesIn(folder));
    }

    @Test
    void aFileTakesAnotherNameInItsFolderInPlaceOfTheFileThatHasIt() throws IOException {
        var file = Files.writeString(folder.resolve("a.txt"), "a");
        var taken = Files.writeString(folder.resolve("b.txt"), "b");

        HeldFiles.rename(file, taken);

        assertEquals("a", Files.readString(taken));
        assertEquals(List.of(folder, taken), LinkedWorkspaceFixture.filesIn(folder));
        assertThrows(NoSuchFileException.class, () -> HeldFiles.rename(file, taken));
        assertEquals("a", Files.readString(taken));
    }

    @Test
    void aRenameMovesALinkItselfAndFollowsNoneOnTheWay() throws IOException {
        var theirs = elsewhere.resolve("theirs.txt");
        var before = LinkedWorkspaceFixture.filesIn(elsewhere);
        var throughALink = Files.createSymbolicLink(folder.resolve("way"), elsewhere).resolve("theirs.txt");
        var link = Files.createSymbolicLink(folder.resolve("link.txt"), theirs);
        var renamed = folder.resolve("renamed.txt");

        assertThrows(IOException.class, () -> HeldFiles.rename(throughALink, throughALink.resolveSibling("mine.txt")));
        HeldFiles.rename(link, renamed);
        HeldFiles.rename(Files.writeString(folder.resolve("a.txt"), "a"), renamed);

        assertFalse(Files.isSymbolicLink(renamed), "the link is replaced, not written through");
        assertEquals("a", Files.readString(renamed));
        assertEquals("theirs", Files.readString(theirs));
        assertEquals(before, LinkedWorkspaceFixture.filesIn(elsewhere));
    }

    /** A path longer than the system takes cannot be looked up whole, so only the folder held open leads to the file. */
    @Test
    void aRenameIsMadeInTheFolderHeldOpenAndNotByItsPath() throws IOException {
        var level = "d".repeat(200);
        var top = Files.createDirectory(folder.resolve("top"));
        var outer = folder.resolve("outer");
        var deep = top;
        for (int i = 0; i < LEVELS; i++) {
            Files.move(top, Files.createDirectory(outer).resolve(level));
            Files.move(outer, top);
            deep = deep.resolve(level);
        }
        var file = deep.resolve("a.txt");
        try {
            HeldFiles.write(file, "a");
            assertThrows(FileSystemException.class, () -> Files.readAttributes(file, BasicFileAttributes.class));

            HeldFiles.rename(file, file.resolveSibling("b.txt"));
        } finally {
            // By path, no one could delete it.
            for (int i = 0; i < LEVELS; i++) {
                Files.move(top.resolve(level), outer);
                Files.delete(top);
                Files.move(outer, top);
            }
        }

        assertEquals(List.of(top, top.resolve("b.txt")), LinkedWorkspaceFixture.filesIn(top));
        assertEquals("a", Files.readString(top.resolve("b.txt")));
    }

    @Test
    void anEmptyFileIsMadeWithThePermissionsOfAnother() throws IOException {
        var file = Files.writeString(folder.resolve("a.sh"), "a");
        for (var permissions : List.of("rwxrwxrwx", "r--------", "rw-r--r--")) {
            Files.setPosixFilePermissions(file, PosixFilePermissions.fromString(permissions));
            var like = folder.resolve(permissions);

            HeldFiles.makeEmptyLike(file, like);

            assertEquals(permissions, PosixFilePermissions.toString(Files.getPosixFilePermissions(like)));
            assertEquals(0, Files.size(like));
        }
        assertEquals("a", Files.readString(file));
    }

    @Test
    void onlyTheFoldersMadeForAFileAreGivenBackToRemove() throws IOException {
        var file = folder.resolve("one/two/a.txt");

        var made = Objects.requireNonNull(HeldFiles.makeFolderFor(file));

        assertNull(HeldFiles.makeFolderFor(file), "the folder is there by now");
        assertTrue(made.removeMade());
        assertEquals(List.of(folder), LinkedWorkspaceFixture.filesIn(folder));
    }

    @Test
    void aLinkAtTheNameOrOnTheWayIsNeverFollowed() throws IOException {
        var theirs = elsewhere.resolve("theirs.txt");
        var before = LinkedWorkspaceFixture.filesIn(elsewhere);
        var onTheWay = Files.createSymbolicLink(folder.resolve("way"), elsewhere);
        var atTheName = Files.createSymbolicLink(folder.resolve("name.txt"), theirs);

        for (var file : List.of(onTheWay.resolve("theirs.txt"), atTheName)) {
            assertThrows(IOException.class, () -> HeldFiles.readString(file), file.toString());
            assertThrows(IOException.class, () -> HeldFiles.write(file, "mine"), file.toString());
            assertThrows(IOException.class, () -> HeldFiles.append(file, "mine"), file.toString());
        }
        var throughTheLink = onTheWay.resolve("theirs.txt");
        var newThroughTheLink = onTheWay.resolve("new/a.txt");
        assertThrows(IOException.class, () -> HeldFiles.deleteIfExists(throughTheLink));
        assertThrows(IOException.class, () -> HeldFiles.list(onTheWay));
        assertThrows(IOException.class, () -> HeldFiles.makeFolderFor(newThroughTheLink));

        HeldFiles.deleteIfExists(atTheName);
        assertFalse(Files.isSymbolicLink(atTheName), "a link goes as a link");
        assertEquals("theirs", Files.readString(theirs));
        assertEquals(before, LinkedWorkspaceFixture.filesIn(elsewhere));
    }

    @Test
    void aFileAnotherNameSharesIsReadAndNotWritten() throws IOException {
        var shared = Files.createLink(folder.resolve("shared.txt"), elsewhere.resolve("theirs.txt"));

        assertEquals("theirs", HeldFiles.readString(shared));
        assertThrows(FileSystemException.class, () -> HeldFiles.write(shared, "mine"));
        assertThrows(FileSystemException.class, () -> HeldFiles.append(shared, "mine"));
        assertEquals("theirs", Files.readString(elsewhere.resolve("theirs.txt")));
    }

    @Test
    void aFolderListsItsEntriesAndMarksALinkToAFolderAsOne() throws IOException {
        Files.createDirectory(folder.resolve("sub"));
        Files.writeString(folder.resolve("a.txt"), "a");
        Files.createSymbolicLink(folder.resolve("to-folder"), elsewhere);
        Files.createSymbolicLink(folder.resolve("to-nothing"), folder.resolve("gone"));

        assertEquals(Set.of(new Entry("sub", true), new Entry("a.txt", false), new Entry("to-folder", true),
                new Entry("to-nothing", false)), HeldFiles.list(folder).stream().collect(Collectors.toUnmodifiableSet()));
    }

    @Test
    void whatIsNotTextFailsAsAnyReadOfTextDoes() throws IOException {
        var file = Files.write(folder.resolve("bytes.bin"), new byte[] {(byte) 0xff, (byte) 0xfe});

        assertThrows(MalformedInputException.class, () -> HeldFiles.readString(file));
    }
}
