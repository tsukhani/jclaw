import org.junit.jupiter.api.Test;
import play.Play;
import play.test.UnitTest;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * The image caps glibc's malloc arenas as jclaw.sh's Linux start does (JF-1505): on a 48-core host the
 * default kept about 545 MB of freed native memory after one load burst. The image's server never runs
 * through do_start_prod, so its runtime stage carries the variable itself.
 */
class MallocArenaLimitTest extends UnitTest {

    @Test
    void theImagesRuntimeStageCapsMallocArenasAtTwo() throws Exception {
        var dockerfile = Files.readString(Path.of(Play.applicationPath.getAbsolutePath()).resolve("Dockerfile"));
        var runtimeStage = dockerfile.substring(dockerfile.lastIndexOf("\nFROM "));
        List<String> arenaLines = runtimeStage.lines()
                .filter(l -> !l.stripLeading().startsWith("#") && l.contains("MALLOC_ARENA_MAX"))
                .toList();
        assertEquals(List.of("ENV MALLOC_ARENA_MAX=2"), arenaLines);
    }
}
