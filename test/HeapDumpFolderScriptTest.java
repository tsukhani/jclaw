import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import play.Play;
import play.test.UnitTest;
import utils.SandboxHiddenRoots;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.regex.Pattern;

/**
 * JF-1767: a memory dump holds every key and password JClaw had decrypted, and the Main Agent reads {@code logs/}. Runs
 * {@code prune_heap_dumps} as jclaw.sh and docker-entrypoint.sh each write it, and reads where both launches put a dump.
 */
class HeapDumpFolderScriptTest extends UnitTest {

    @TempDir Path home;

    @ParameterizedTest
    @ValueSource(strings = {"jclaw.sh", "docker-entrypoint.sh"})
    void aDumpAnEarlierReleaseLeftInTheLogsMovesToTheClosedFolder(String script) throws Exception {
        dump("logs/heap-oom-20261001T000000Z-7.hprof");
        Files.writeString(home.resolve("logs/application.log"), "a line");

        assertEquals("", prune(script));

        assertEquals(List.of("application.log"), names("logs"));
        assertEquals(List.of("heap-oom-20261001T000000Z-7.hprof"), names("data/heap-dumps"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"jclaw.sh", "docker-entrypoint.sh"})
    void theTwoNewestDumpsAreKeptWhicheverFolderTheyWereIn(String script) throws Exception {
        dump("logs/heap-oom-20261001T000000Z-7.hprof");
        dump("logs/heap-oom-20261003T000000Z-7.hprof");
        dump("data/heap-dumps/heap-oom-20261002T000000Z-7.hprof");

        assertEquals("", prune(script));

        assertEquals(List.of(), names("logs"));
        assertEquals(List.of("heap-oom-20261002T000000Z-7.hprof", "heap-oom-20261003T000000Z-7.hprof"), names("data/heap-dumps"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"jclaw.sh", "docker-entrypoint.sh"})
    void aFirstStartGetsTheFolderTheJvmDoesNotCreate(String script) throws Exception {
        Files.createDirectories(home.resolve("logs"));

        assertEquals("", prune(script));

        assertEquals(List.of(), names("data/heap-dumps"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"jclaw.sh", "Dockerfile"})
    void theLaunchPutsADumpInAFolderTheMainAgentCannotRead(String launch) throws Exception {
        var options = Pattern.compile("-XX:HeapDumpPath=(?:/app/)?([^\\s\"]+)").matcher(source(launch)).results()
                .map(found -> found.group(1)).filter(path -> !path.startsWith("[")).toList();
        assertEquals(List.of("data/heap-dumps/heap-oom-${started}-%p.hprof"), options);
        var folder = Play.applicationPath.toPath().toRealPath().resolve("data/heap-dumps");
        assertTrue(SandboxHiddenRoots.closedToMainAgent().stream().anyMatch(folder::startsWith),
                () -> folder + " is not in " + SandboxHiddenRoots.closedToMainAgent());
    }

    private String prune(String script) throws Exception {
        var function = Pattern.compile("(?ms)^prune_heap_dumps\\(\\) \\{\\n.*?^\\}\\n").matcher(source(script));
        assertTrue(function.find(), script + " no longer defines prune_heap_dumps");
        var body = function.group().replace("/app/", home + "/");
        var process = new ProcessBuilder("bash", "-c", "set -euo pipefail\n" + body + "prune_heap_dumps \"$1\"\n", "bash", home.toString())
                .redirectErrorStream(true).start();
        var out = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(process.waitFor(Duration.ofSeconds(30)), "the script hung");
        assertEquals(0, process.exitValue(), out);
        return out;
    }

    private void dump(String path) throws IOException {
        Files.createDirectories(home.resolve(path).getParent());
        Files.writeString(home.resolve(path), "memory");
    }

    private List<String> names(String folder) throws IOException {
        try (var files = Files.list(home.resolve(folder))) {
            return files.map(file -> file.getFileName().toString()).sorted().toList();
        }
    }

    private static String source(String file) throws IOException {
        return Files.readString(Play.applicationPath.toPath().resolve(file));
    }
}
