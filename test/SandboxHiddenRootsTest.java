import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import play.test.UnitTest;
import utils.SandboxHiddenRoots;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** One name for each folder, whichever of its names it was written with, so every sandbox check compares like with like. */
@EnabledOnOs(OS.MAC)
class SandboxHiddenRootsTest extends UnitTest {

    private static final Path DATA_VOLUME = Path.of("/System/Volumes/Data");

    private Path folder;

    @BeforeEach
    void setUp() throws IOException {
        folder = Files.createTempDirectory("jf1545-names-").toRealPath();
    }

    @AfterEach
    void tearDown() throws IOException {
        Files.delete(folder);
    }

    private static Path underTheDataVolume(Path path) {
        return Path.of(DATA_VOLUME + path.toString());
    }

    @Test
    void aFolderWrittenUnderTheDataVolumeGetsTheNameItHasAtTheRoot() throws IOException {
        assumeTrue(Files.exists(underTheDataVolume(folder)), "this Mac has no such name for " + folder);
        for (var path : List.of(folder, folder.resolve("not-made-yet/below"))) {
            assertEquals(path, SandboxHiddenRoots.canonical(underTheDataVolume(path)));
            assertEquals(path, SandboxHiddenRoots.spelled(underTheDataVolume(path)));
        }
    }

    /** {@code /System} is another folder than the data volume's own, and most Macs have a few there that the root lacks. */
    @Test
    void aFolderTheRootDoesNotShowKeepsItsNameUnderTheDataVolume() throws IOException {
        List<Path> own;
        try (var all = Files.list(DATA_VOLUME)) {
            own = all.filter(Files::isDirectory).filter(p -> !shownAtTheRoot(p)).toList();
        }
        assertTrue(own.contains(DATA_VOLUME.resolve("System")), own.toString());

        for (var path : own) {
            assertEquals(path, SandboxHiddenRoots.canonical(path));
            assertEquals(path, SandboxHiddenRoots.spelled(path));
        }
    }

    private static boolean shownAtTheRoot(Path inDataVolume) {
        try {
            return Files.isSameFile(inDataVolume, Path.of("/").resolve(inDataVolume.getFileName()));
        } catch (IOException _) {
            return false;
        }
    }
}
