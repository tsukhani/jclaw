import org.junit.jupiter.api.Test;
import play.Play;
import play.test.UnitTest;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.IntStream;

/** A rule over all of test/: only {@link AwaitFixture} names Awaitility's entry point, so every wait goes through it. */
class AwaitFixtureConformanceTest extends UnitTest {

    private static final Pattern ENTRY_POINT = Pattern.compile("\\borg\\.awaitility\\.Awaitility\\b");

    /** Awaitility's own await() polls on another thread and fails for uncaught exceptions anywhere in the JVM. */
    @Test
    void everyWaitGoesThroughAwaitFixture() throws Exception {
        List<String> sites;
        try (var files = Files.walk(Play.applicationPath.toPath().resolve("test"))) {
            sites = files.filter(p -> p.toString().endsWith(".java") && !p.endsWith("AwaitFixture.java"))
                    .flatMap(p -> {
                        var lines = lines(p);
                        return IntStream.range(0, lines.size())
                                .filter(i -> ENTRY_POINT.matcher(lines.get(i)).find())
                                .mapToObj(i -> p.getFileName() + ":" + (i + 1));
                    })
                    .sorted()
                    .toList();
        }
        assertEquals(List.of(), sites, "wait with AwaitFixture.await(), which keeps the condition on the test's thread");
    }

    private static List<String> lines(Path p) {
        try {
            return Files.readAllLines(p);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
