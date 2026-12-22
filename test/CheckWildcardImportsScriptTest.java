import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import play.Play;
import play.test.UnitTest;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * Runs jclaw.sh's {@code check_wildcard_imports}, the first step of {@code ./jclaw.sh check}, over a scratch
 * {@code app/} and {@code test/} under the script's own {@code set -euo pipefail}, so what it refuses is tested
 * as written rather than restated.
 */
class CheckWildcardImportsScriptTest extends UnitTest {

    private static final String REFUSAL =
            "Wildcard imports are banned in app/ and test/, module imports included. Found in:\n";

    @TempDir Path tmp;

    record Result(int exit, String out) {}

    @Test
    void aTreeOfExplicitImportsPassesWithNoOutput() throws Exception {
        write("app/services/Clean.java", """
                package services;

                import java.util.List;
                import static java.util.Objects.requireNonNull;

                class Clean {}
                """);

        assertEquals(new Result(0, ""), check());
    }

    @Test
    void aPackageWildcardIsRefusedAndItsFileNamed() throws Exception {
        write("app/services/Wild.java", "package services;\n\nimport java.util.*;\n\nclass Wild {}\n");

        assertEquals(new Result(1, REFUSAL + "app/services/Wild.java\n"), check());
    }

    @Test
    void aStaticWildcardInATestIsRefusedAndItsFileNamed() throws Exception {
        write("test/WildTest.java", "import static org.junit.jupiter.api.Assertions.*;\n\nclass WildTest {}\n");

        assertEquals(new Result(1, REFUSAL + "test/WildTest.java\n"), check());
    }

    @Test
    void aModuleImportIsRefusedAsTheWildcardItIs() throws Exception {
        write("app/services/Mod.java", "package services;\n\nimport module java.base;\n\nclass Mod {}\n");

        assertEquals(new Result(1, REFUSAL + "app/services/Mod.java\n"), check());
    }

    @Test
    void importModuleInsideAStringLiteralIsNotAnImport() throws Exception {
        write("test/DetectorTest.java", """
                class DetectorTest {
                    String line = "ERROR failed to import module foo";
                }
                """);

        assertEquals(new Result(0, ""), check());
    }

    // --- helpers ---

    private void write(String relative, String source) throws Exception {
        var file = tmp.resolve(relative);
        Files.createDirectories(file.getParent());
        Files.writeString(file, source);
    }

    private Result check() throws Exception {
        Files.createDirectories(tmp.resolve("app"));
        Files.createDirectories(tmp.resolve("test"));
        var script = Files.readString(Path.of(Play.applicationPath.getAbsolutePath(), "jclaw.sh"));
        var m = Pattern.compile("(?ms)^check_wildcard_imports\\(\\) \\{\\n.*?^\\}\\n").matcher(script);
        assertTrue(m.find(), "jclaw.sh no longer defines check_wildcard_imports");
        var pb = new ProcessBuilder("/bin/bash", "-c", "set -euo pipefail\n" + m.group() + "check_wildcard_imports\n")
                .directory(tmp.toFile())
                .redirectErrorStream(true);
        var p = pb.start();
        var out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(p.waitFor(30, TimeUnit.SECONDS), "the check hung");
        return new Result(p.exitValue(), out);
    }
}
