import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import services.SkillVaultConverter;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Every skill this repository ships is in the vault format (JF-410, M3's D22): a dry run of the converter changes
 * nothing in it, so no bundled skill reaches the library marked Old format, and none is rewritten on its way there.
 */
class BundledSkillsFormatTest extends UnitTest {

    @Test
    void convertingABundledSkillChangesNothing() throws Exception {
        var changed = new ArrayList<String>();
        int seen = 0;
        try (var dirs = Files.list(Path.of("skills"))) {
            for (var dir : dirs.sorted().toList()) {
                if (!Files.isRegularFile(dir.resolve("SKILL.md"))) continue;
                seen++;
                var converted = SkillVaultConverter.convert(dir);
                boolean rewritten = converted.files().values().stream().anyMatch(o -> o.text() != null);
                if (converted.conversion().changed() || rewritten || !converted.conversion().checks().isEmpty()) {
                    changed.add(dir.getFileName() + ": " + utils.GsonHolder.GSON.toJson(converted.conversion()));
                }
            }
        }
        assertTrue(seen >= 20, "the bundled skills were read: " + seen);
        assertEquals(List.of(), changed);
    }
}
