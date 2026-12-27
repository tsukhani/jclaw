import org.junit.jupiter.api.Test;
import play.Play;
import play.test.UnitTest;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;

/**
 * An interrupt delivered while a thread is blocked in an H2 {@code FileChannel} read or write closes the channel,
 * and the file database with it (AGENTS.md Known pitfalls, JF-15). So every {@code Thread.interrupt()} on another
 * thread, and every {@code Future.cancel(true)}, is listed in {@code archunit_store/thread-interrupt-sites} with why
 * its thread touches no H2 or JPA. {@code Thread.currentThread().interrupt()} only restores the flag a caught
 * {@code InterruptedException} cleared, and is no site.
 */
class ThreadInterruptConformanceTest extends UnitTest {

    private static final Path STORE = Path.of(Play.applicationPath.getAbsolutePath(), "archunit_store", "thread-interrupt-sites");
    /** A site starts after a separator or right after the site before it. */
    private static final Pattern SITE = Pattern.compile(
            "(?:\\G|[\\s;=(){}!,])([^\\s;=(){}!,]+(?:\\([^()]*\\))?)\\.(interrupt\\(\\)|cancel\\(true\\))");

    @Test
    void everyInterruptOfAnotherThreadAndEveryForcedCancelIsListedWithWhyItTouchesNoDatabase() throws IOException {
        var unlisted = new ArrayList<String>();
        var stored = stored();
        scanApp().forEach((site, count) -> {
            if (count > stored.getOrDefault(site, 0)) unlisted.add(site + " (" + count + " in the source)");
        });
        assertEquals(List.of(), unlisted, "these interrupt a thread or force-cancel a future, and "
                + STORE.getFileName() + " does not list them. If the thread can touch H2 or JPA, stop it with a "
                + "volatile flag instead; otherwise add a line saying why it cannot");
    }

    @Test
    void everyStoreLineStillMatchesASite() throws IOException {
        var stale = new ArrayList<String>();
        var found = scanApp();
        stored().forEach((site, count) -> {
            if (found.getOrDefault(site, 0) < count) stale.add(site + " (" + count + " listed)");
        });
        assertEquals(List.of(), stale, "these lines in " + STORE.getFileName()
                + " match fewer sites than they list: delete the line, or lower its count, by hand");
    }

    @Test
    void theScanCountsInterruptsAndForcedCancelsButNotARestoredFlagOrAComment() {
        var source = """
                worker.interrupt();
                if (out != null) out.interrupt();
                threads.get(0).interrupt();
                future.cancel(true);
                future.cancel(false);
                Thread.currentThread().interrupt();
                // reader.interrupt();
                /* other.cancel(true); */
                """;
        assertEquals(Map.of("x.java | worker.interrupt()", 1, "x.java | out.interrupt()", 1,
                "x.java | threads.get(0).interrupt()", 1, "x.java | future.cancel(true)", 1), sites("x.java", source));
    }

    private static Map<String, Integer> scanApp() throws IOException {
        var app = Path.of(Play.applicationPath.getAbsolutePath(), "app");
        var all = new TreeMap<String, Integer>();
        try (var files = Files.walk(app)) {
            for (var file : files.filter(p -> p.toString().endsWith(".java")).sorted().toList()) {
                sites(app.relativize(file).toString(), Files.readString(file)).forEach((k, v) -> all.merge(k, v, Integer::sum));
            }
        }
        return all;
    }

    /** The interrupt and forced-cancel sites in one file, as {@code "file | receiver.call"} to their count. */
    static Map<String, Integer> sites(String file, String source) {
        var found = new TreeMap<String, Integer>();
        var m = SITE.matcher(ResourceLeakGateConformanceTest.withoutComments(source));
        while (m.find()) {
            if (m.group(1).equals("Thread.currentThread()")) continue;
            found.merge(file + " | " + m.group(1) + "." + m.group(2), 1, Integer::sum);
        }
        return found;
    }

    private static Map<String, Integer> stored() throws IOException {
        var stored = new TreeMap<String, Integer>();
        for (var line : Files.readAllLines(STORE)) {
            if (line.isBlank() || line.startsWith("#")) continue;
            var fields = line.split(" \\| ", 4);
            assertEquals(4, fields.length, "a store line needs file | receiver.call | count | reason: " + line);
            assertTrue(!fields[3].isBlank(), "a store line needs its reason: " + line);
            stored.put(fields[0] + " | " + fields[1], Integer.parseInt(fields[2]));
        }
        return stored;
    }
}
