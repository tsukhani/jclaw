import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import play.Play;
import play.test.UnitTest;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 * Runs jclaw.sh's {@code junit_counts}, which {@code ./jclaw.sh test}'s summary and verdict read the backend run
 * from, under the script's own {@code set -euo pipefail}, against reports shaped as Gradle's test task writes them:
 * one {@code TEST-<class>.xml} per class.
 */
class JunitCountsScriptTest extends UnitTest {

    @TempDir Path tmp;

    record Result(int exit, String out) {}

    @Test
    void aPassingClassAndAFailedOneAreCountedApartWithEveryTest() throws Exception {
        report("AbsoluteDatesTest", passing(3));
        report("PlaywrightToolTest", PLAYWRIGHT_FAILED);
        assertEquals(new Result(0, "[1 1 5]\n"), counts(tmp));
    }

    @Test
    void aClassThatEndedInAnErrorHasNotPassed() throws Exception {
        report("ZonedClockTest", ERRORED);
        assertEquals(new Result(0, "[0 1 1]\n"), counts(tmp));
    }

    @Test
    void aClassWhoseTestsWereAllSkippedHasPassed() throws Exception {
        report("DatabaseCardReadoutBrowserTest", SKIPPED);
        assertEquals(new Result(0, "[1 0 1]\n"), counts(tmp));
    }

    @Test
    void onlyTheReportsCountNotGradlesOtherFiles() throws Exception {
        report("AbsoluteDatesTest", passing(2));
        Files.createDirectories(tmp.resolve("binary"));
        Files.writeString(tmp.resolve("binary/results.bin"), "<testsuite failures=\"9\" errors=\"9\" tests=\"9\">");
        assertEquals(new Result(0, "[1 0 2]\n"), counts(tmp));
    }

    @Test
    void anEmptyDirectoryCountsZero() throws Exception {
        assertEquals(new Result(0, "[0 0 0]\n"), counts(tmp));
    }

    @Test
    void aMissingDirectoryCountsZeroAndDoesNotEndTheScript() throws Exception {
        assertEquals(new Result(0, "[0 0 0]\n"), counts(tmp.resolve("absent")));
    }

    // --- fixtures ---

    private static String passing(int tests) {
        var cases = IntStream.range(0, tests)
                .mapToObj(i -> "  <testcase name=\"case" + i + "()\" classname=\"AbsoluteDatesTest\" time=\"0.001\"/>\n")
                .collect(Collectors.joining());
        return HEADER.formatted("AbsoluteDatesTest", tests, 0, 0, 0) + cases + FOOTER;
    }

    private static final String HEADER = """
            <?xml version="1.0" encoding="UTF-8"?>
            <testsuite name="%s" tests="%d" skipped="%d" failures="%d" errors="%d" timestamp="2026-12-02T07:00:00.000Z" hostname="host" time="0.5">
              <properties/>
            """;

    private static final String FOOTER = """
              <system-out><![CDATA[]]></system-out>
              <system-err><![CDATA[]]></system-err>
            </testsuite>
            """;

    private static final String PLAYWRIGHT_FAILED = HEADER.formatted("PlaywrightToolTest", 2, 0, 1, 0) + """
              <testcase name="navigates()" classname="PlaywrightToolTest" time="1.2"/>
              <testcase name="screenshots()" classname="PlaywrightToolTest" time="2.4">
                <failure message="expected: &lt;1&gt; but was: &lt;2&gt;" type="org.opentest4j.AssertionFailedError">org.opentest4j.AssertionFailedError: expected: &lt;1&gt; but was: &lt;2&gt;
              </failure>
              </testcase>
            """ + FOOTER;

    private static final String ERRORED = HEADER.formatted("ZonedClockTest", 1, 0, 0, 1) + """
              <testcase name="initializationError" classname="ZonedClockTest" time="0.0">
                <error message="boom" type="java.lang.IllegalStateException">java.lang.IllegalStateException: boom
              </error>
              </testcase>
            """ + FOOTER;

    private static final String SKIPPED = HEADER.formatted("DatabaseCardReadoutBrowserTest", 1, 1, 0, 0) + """
              <testcase name="readsTheCard()" classname="DatabaseCardReadoutBrowserTest" time="0.0">
                <skipped/>
              </testcase>
            """ + FOOTER;

    // --- helpers ---

    private void report(String cls, String xml) throws Exception {
        Files.writeString(tmp.resolve("TEST-" + cls + ".xml"), xml);
    }

    private Result counts(Path dir) throws Exception {
        var script = Files.readString(Path.of(Play.applicationPath.getAbsolutePath(), "jclaw.sh"));
        var m = Pattern.compile("(?ms)^junit_counts\\(\\) \\{\\n.*?^\\}\\n").matcher(script);
        assertTrue(m.find(), "jclaw.sh no longer defines junit_counts");
        var pb = new ProcessBuilder("/bin/bash", "-c", "set -euo pipefail\n" + m.group()
                + "n=$(junit_counts \"$DIR\")\necho \"[$n]\"\n").redirectErrorStream(true);
        pb.environment().put("DIR", dir.toString());
        var p = pb.start();
        var out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(p.waitFor(Duration.ofSeconds(30)), "the harness hung");
        return new Result(p.exitValue(), out);
    }
}
