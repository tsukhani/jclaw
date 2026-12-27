import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import services.SkillPromotionService;
import services.SkillVaultConverter;
import utils.GsonHolder;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;

/**
 * Every skill this repository ships is in the vault format (JF-410): a dry run of the converter changes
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
                    changed.add(dir.getFileName() + ": " + GsonHolder.GSON.toJson(converted.conversion()));
                }
            }
        }
        assertTrue(seen >= 20, "the bundled skills were read: " + seen);
        assertEquals(List.of(), changed);
    }

    /**
     * A bundled skill's references/ holds nothing the converter would send to tools/ were it found outside both: an
     * imported skill laid out the same way lands where the bundled one is.
     */
    @Test
    void nothingInABundledSkillsReferencesWouldBeATool() throws Exception {
        var tools = new ArrayList<String>();
        try (var dirs = Files.list(Path.of("skills"))) {
            for (var dir : dirs.sorted().toList()) {
                var references = dir.resolve("references");
                if (!Files.isRegularFile(dir.resolve("SKILL.md")) || !Files.isDirectory(references)) continue;
                var unwrapped = Files.createTempDirectory("bundled-references-").resolve(dir.getFileName().toString());
                try {
                    Files.createDirectories(unwrapped);
                    Files.copy(dir.resolve("SKILL.md"), unwrapped.resolve("SKILL.md"));
                    try (var walk = Files.walk(references)) {
                        for (var file : walk.filter(Files::isRegularFile).toList()) {
                            var to = unwrapped.resolve(references.relativize(file).toString());
                            Files.createDirectories(to.getParent());
                            Files.copy(file, to, StandardCopyOption.COPY_ATTRIBUTES);
                        }
                    }
                    for (var moved : SkillVaultConverter.convert(unwrapped).conversion().moved()) {
                        if (moved.to().startsWith("tools/")) tools.add(dir.getFileName() + ": references/" + moved.from());
                    }
                } finally {
                    SkillPromotionService.deleteRecursive(unwrapped.getParent());
                }
            }
        }
        assertEquals(List.of(), tools);
    }
}
