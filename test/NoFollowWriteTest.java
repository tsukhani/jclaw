import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import utils.NoFollowWrite;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * JF-731: an agent tool's write changes only the file at the name it was given. One another name shares, a hard link
 * such as a command could make to a program a loosened MCP server starts, is refused, as the workspace path guard
 * refuses one; so is a symbolic link at the name. A file with one name is written, appended to and streamed to.
 */
class NoFollowWriteTest extends UnitTest {

    private static final String SHARED = "another name shares this file (a hard link), so writing it would change that"
            + " file too";

    private Path root;
    private Path program;

    @BeforeEach
    void setUp() throws IOException {
        root = Files.createTempDirectory("jf731-write-");
        program = Files.writeString(root.resolve("server.js"), "serve()\n");
    }

    @AfterEach
    void tearDown() throws IOException {
        try (var walk = Files.walk(root)) {
            for (var p : walk.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
        }
    }

    @Test
    void everyWriteToAFileAnotherNameSharesIsRefusedAndTheFileKept() throws IOException {
        var link = Files.createLink(root.resolve("notes.txt"), program);

        for (var write : List.<Write>of(f -> NoFollowWrite.write(f, bytes("planted()\n")),
                f -> NoFollowWrite.writeString(f, "planted()\n"), f -> NoFollowWrite.append(f, "planted()\n"),
                f -> NoFollowWrite.newOutputStream(f).close())) {
            var refused = assertThrows(FileSystemException.class, () -> write.to(link));
            assertEquals(link.toString(), refused.getFile());
            assertEquals(SHARED, refused.getReason());
        }

        assertEquals("serve()\n", Files.readString(program));
        assertEquals(2, Files.getAttribute(program, "unix:nlink"));
    }

    @Test
    void aSymbolicLinkAtTheNameIsRefusedAndWhereItLeadsKept() throws IOException {
        var link = Files.createSymbolicLink(root.resolve("link"), program);

        assertThrows(IOException.class, () -> NoFollowWrite.writeString(link, "planted()\n"));
        assertThrows(IOException.class, () -> NoFollowWrite.append(link, "planted()\n"));
        assertThrows(IOException.class, () -> {
            try (var _ = NoFollowWrite.newOutputStream(link)) {
                fail("opened a stream through the link");
            }
        });

        assertEquals("serve()\n", Files.readString(program));
        assertEquals(program, Files.readSymbolicLink(link));
    }

    @Test
    void aFileWithOneNameIsWrittenAppendedAndStreamed() throws IOException {
        NoFollowWrite.writeString(program, "one\n");
        NoFollowWrite.append(program, "two\n");
        assertEquals("one\ntwo\n", Files.readString(program));

        try (var out = NoFollowWrite.newOutputStream(program)) {
            out.write(bytes("three\n"));
        }
        assertEquals("three\n", Files.readString(program));

        NoFollowWrite.append(root.resolve("new.log"), "made");
        assertEquals("made", Files.readString(root.resolve("new.log")));
    }

    @FunctionalInterface
    private interface Write {
        void to(Path file) throws IOException;
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }
}
