import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * A shared library whose constructor creates a file, so a test can tell which process loaded it from where the file
 * appears (JF-686): named in {@code LD_PRELOAD}, it runs in every process started with that variable.
 */
public final class MarkingLibrary {

    private static final Path CC = Path.of("/usr/bin/cc");

    private MarkingLibrary() {}

    /** Builds one in {@code dir} that creates {@code marker}; the test is skipped where no C compiler is installed. */
    public static Path build(Path dir, Path marker) throws IOException, InterruptedException {
        assumeTrue(Files.isExecutable(CC), "no C compiler to build the library with");
        var name = "jf686-marking-" + UUID.randomUUID().toString().substring(0, 8);
        var source = Files.writeString(dir.resolve(name + ".c"), """
                #include <fcntl.h>
                #include <unistd.h>
                __attribute__((constructor)) static void mark(void) {
                    int fd = open(MARKER, O_WRONLY | O_CREAT, 0600);
                    if (fd >= 0) close(fd);
                }
                """);
        var library = dir.resolve(name + ".so");
        try {
            var cc = new ProcessBuilder(CC.toString(), "-shared", "-fPIC", "-DMARKER=\"" + marker + "\"", "-o",
                    library.toString(), source.toString()).redirectErrorStream(true).start();
            var out = new String(cc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertEquals(0, cc.waitFor(), out);
        } finally {
            Files.delete(source);
        }
        return library;
    }
}
