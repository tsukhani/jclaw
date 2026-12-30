import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.AnnotatedElementContext;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.io.TempDirFactory;
import play.Play;
import play.test.UnitTest;
import services.GitCheckout;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * The commit reported by the Settings panels.
 *
 * <p>The suite runs from the JClaw checkout, so {@code describe()} is expected to
 * answer here — but the shape is what is asserted, not a literal id, which would
 * change with every commit including the one adding this test. The null case (a
 * packaged install with no repository) is a folder
 * without a {@code .git}.
 */
class GitCheckoutTest extends UnitTest {

    @Test
    void reportsAnAbbreviatedCommitForThisCheckout() {
        var describe = GitCheckout.describe();
        assertNotNull(describe, "the test suite runs from a git checkout, so a commit is expected");
        // "-dirty" is appended, not substituted, so strip it before checking the id.
        var id = describe.endsWith("-dirty")
                ? describe.substring(0, describe.length() - "-dirty".length())
                : describe;
        assertTrue(id.matches("[0-9a-f]{8,}"),
                "expected an abbreviated hex commit id, got: " + describe);
    }

    /**
     * Two calls in a row must agree. describe() shells out twice — once for the id and
     * once for the dirty check — so a caller could otherwise see a torn answer; this
     * also catches the id being read from something that mutates per invocation.
     */
    @Test
    void isStableAcrossCalls() {
        assertEquals(GitCheckout.describe(), GitCheckout.describe());
    }

    /** The folder sits inside this checkout, whose commit git would report for it (JF-1747). */
    @Test
    void aPackagedInstallInsideSomeoneElsesRepositoryReportsNoCommit(@TempDir(factory = InCheckout.class) Path install) {
        assertNull(GitCheckout.describe(install.toFile()));
    }

    static class InCheckout implements TempDirFactory {
        @Override
        public Path createTempDirectory(AnnotatedElementContext element, ExtensionContext context) throws IOException {
            return Files.createTempDirectory(Files.createDirectories(Play.applicationPath.toPath().resolve("tmp")), "packaged-");
        }
    }
}
