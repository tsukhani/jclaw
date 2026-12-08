import org.junit.jupiter.api.Test;
import play.Play;
import play.test.UnitTest;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Pattern;

/** A rule over all of app/: every RetryScheduler future is awaited with an untimed get(). */
class RetrySchedulerWaitConformanceTest extends UnitTest {

    /** A timed park on many virtual threads is JDK-8373224; the send's own HTTP timeouts bound the wait. */
    @Test
    void noRetrySchedulerFutureIsAwaitedWithATimeout() throws Exception {
        var timedWait = Pattern.compile("RetryScheduler\\.schedule\\((?:(?!;).)*?\\)\\s*\\.get\\(\\s*[^)\\s]",
                Pattern.DOTALL);
        List<Path> offenders;
        try (var files = Files.walk(Play.applicationPath.toPath().resolve("app"))) {
            offenders = files.filter(p -> p.toString().endsWith(".java"))
                    .filter(p -> timedWait.matcher(readUnchecked(p)).find())
                    .toList();
        }
        assertTrue(offenders.isEmpty(), () -> "await a RetryScheduler future with an untimed get(): " + offenders);
    }

    private static String readUnchecked(Path p) {
        try {
            return Files.readString(p);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
