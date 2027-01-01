import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import play.test.UnitTest;
import services.factory.FactoryHome;
import services.factory.FactoryProcess;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

/** {@link FactoryHome}'s settings grammar, validation, atomic rewrite and sandbox-to-story lookup (JCLAW-1392). */
class FactorySettingsTest extends UnitTest {

    @TempDir
    Path dir;

    private static String check(String key, String value) {
        return FactoryHome.validate(Map.of(key, value));
    }

    @Test
    void integerKeysAcceptOneAndRefuseZero() {
        for (var key : new String[] {"FACTORY_MAX_PARALLEL", "FACTORY_POLL_SECONDS"}) {
            assertNull(check(key, "1"), key);
            assertNull(check(key, "2147483647"), key);
            for (var bad : new String[] {"0", "-1", "1.5", "abc", " 2", "2 ", "", "+2", "2147483648"}) {
                var err = check(key, bad);
                assertNotNull(err, () -> key + "=" + bad);
                assertTrue(err.contains(key), err);
            }
        }
    }

    @Test
    void modelMustBeNonBlankAndUnknownKeysAreRefused() {
        assertNull(check("FACTORY_MODEL", "claude-opus-5-5"));
        assertNotNull(check("FACTORY_MODEL", ""));
        assertNotNull(check("FACTORY_MODEL", "   "));
        assertNotNull(check("FACTORY_MODEL", "a\nFACTORY_MAX_PARALLEL=99"));
        // A repository's own settings file sets its containers' processors.
        for (var key : List.of("FACTORY_HOME", "FACTORY_CPUS")) {
            assertEquals(key + " is not a factory setting; accepted keys are FACTORY_MAX_PARALLEL, FACTORY_POLL_SECONDS, "
                    + "FACTORY_MODEL.", check(key, "6"));
        }
        assertNotNull(FactoryHome.validate(Map.of()));
    }

    @Test
    void readSettingsFollowsTheHarnessGrammar() throws Exception {
        assertTrue(FactoryHome.readSettings(dir.resolve("missing.env")).isEmpty());

        var file = dir.resolve("settings.env");
        Files.writeString(file, """
                # FACTORY_MAX_PARALLEL=1
                  FACTORY_MAX_PARALLEL=4
                not a setting line
                FACTORY_MODEL=a=b
                FACTORY_MAX_PARALLEL=5
                """);
        var read = FactoryHome.readSettings(file);
        assertEquals("5", read.get("FACTORY_MAX_PARALLEL"));
        assertEquals("a=b", read.get("FACTORY_MODEL"));
        assertEquals(2, read.size(), read::toString);
    }

    @Test
    void writeSettingsKeepsOtherLinesReplacesInPlaceAndAppends() throws Exception {
        var file = dir.resolve("settings.env");
        Files.writeString(file, """
                # my settings
                FACTORY_POLL_SECONDS=4
                OTHER=kept

                FACTORY_MODEL=claude-x
                """);
        var updates = new LinkedHashMap<String, String>();
        updates.put("FACTORY_POLL_SECONDS", "3");
        updates.put("FACTORY_MAX_PARALLEL", "5");
        FactoryHome.writeSettings(file, updates);

        assertEquals("""
                # my settings
                FACTORY_POLL_SECONDS=3
                OTHER=kept

                FACTORY_MODEL=claude-x
                FACTORY_MAX_PARALLEL=5
                """, Files.readString(file));
        try (var listing = Files.list(dir)) {
            assertEquals(1, listing.count(), "a temp file was left behind");
        }
    }

    @Test
    void writeSettingsCreatesAMissingFile() throws Exception {
        var file = dir.resolve("settings.env");
        FactoryHome.writeSettings(file, Map.of("FACTORY_POLL_SECONDS", "60"));
        assertEquals("FACTORY_POLL_SECONDS=60\n", Files.readString(file));
    }

    @Test
    void tailKeepsTheLastFortyLinesWithinFourThousandCharacters() {
        var sb = new StringBuilder();
        IntStream.rangeClosed(1, 100).forEach(i -> sb.append("line ").append(i).append('\n'));
        var tail = new FactoryProcess.ExecResult(0, sb.toString(), false).tail();
        assertEquals(40, tail.split("\n").length);
        assertTrue(tail.startsWith("line 61\n"), tail);
        assertTrue(tail.endsWith("line 100"), tail);

        var longTail = new FactoryProcess.ExecResult(0, "x".repeat(10_000), false).tail();
        assertEquals(4000, longTail.length());
    }

    @Test
    void theStoryIsReadFromTheWorktreeTheSandboxMounts() {
        var clone = "/Users/op/.jclaw-factory/repositories/my-shop/clone/";
        var wt = clone + ".sandcastle/worktrees/";
        assertEquals("my-shop-LF_2-5", FactoryHome.storyFromMounts(wt + "agent-my-shop-LF_2-5\n" + clone + ".git\n"));
        assertEquals("my-shop-GH-15", FactoryHome.storyFromMounts("/host_mnt" + wt + "factory-land-my-shop-GH-15\n"));
        assertNull(FactoryHome.storyFromMounts(wt + "factory-plan\n"), "the planning sandbox holds no story");
        assertNull(FactoryHome.storyFromMounts(wt + "agent-my-shop-LF-5/sub\n"), "only the worktree root counts");
        assertNull(FactoryHome.storyFromMounts("/elsewhere/agent-my-shop-LF-5\n"));
        assertNull(FactoryHome.storyFromMounts(""));
    }
}
