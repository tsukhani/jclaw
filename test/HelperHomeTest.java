import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import play.test.UnitTest;
import services.HelperHome;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

/** The home and temp folders the image gives the browser and the sidecars (JF-1748). */
class HelperHomeTest extends UnitTest {

    @Test
    void aHelperLivesInTheFolderTheImageNames(@TempDir Path home) throws Exception {
        var temp = Files.createDirectory(home.resolve("tmp"));
        assertEquals(Map.of("HOME", home.toString(), "TMPDIR", temp.toString()), HelperHome.settings(home.toString()));
    }

    @Test
    void aHelperKeepsJClawsOwnHomeWhereNoneIsNamed() {
        assertEquals(Map.of(), HelperHome.settings(null));
        assertEquals(Map.of(), HelperHome.settings(" "));
    }

    /** As in a container run as another user, whose account cannot write to the image's folder. */
    @Test
    void aHelperKeepsJClawsOwnHomeWhereItCouldNotWriteToTheNamedOne(@TempDir Path home) {
        assertEquals(Map.of(), HelperHome.settings(home.toString()));
    }
}
