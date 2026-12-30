import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import services.browser.PlaywrightDriverDir;
import services.browser.PlaywrightNode;
import services.browser.PlaywrightNode.Source;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.stream.Stream;

/** The persistent driver copy playwright.cli.dir names, so a killed JVM leaves no unpacked driver behind. */
class PlaywrightDriverDirTest extends UnitTest {

    private Path root;

    @BeforeEach
    void makeRoot() throws IOException {
        root = Files.createTempDirectory("pw-driver-test");
    }

    @AfterEach
    void removeRoot() throws IOException {
        try (Stream<Path> walk = Files.walk(root)) {
            for (var p : walk.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
        }
    }

    private List<Path> entries() throws IOException {
        try (var list = Files.list(root)) {
            return list.toList();
        }
    }

    @Test
    void theDriverIsUnpackedOnceAndThenReused() throws IOException {
        var dir = PlaywrightDriverDir.install(root, "k");
        assertTrue(Files.isRegularFile(dir.resolve("package/cli.js")));
        assertTrue(Files.isExecutable(dir.resolve("node")), "driver-bundle is on the test classpath");
        assertTrue(PlaywrightDriverDir.isManaged(dir));

        var node = Files.readAttributes(dir.resolve("node"), BasicFileAttributes.class).fileKey();
        assertEquals(dir, PlaywrightDriverDir.install(root, "k"));
        assertEquals(node, Files.readAttributes(dir.resolve("node"), BasicFileAttributes.class).fileKey(),
                "a second install must reuse the copy, not unpack again");
        assertEquals(List.of(dir), entries(), "no staging directory is left behind");
    }

    /** JF-1748: the release bundle and the image carry no Node, and Playwright then unpacked its driver into the temp folder. */
    @Test
    void aDriverWhoseNodeIsADownloadIsInstalledBesideTheBundledOneAndRunsOnThatNode() throws Exception {
        var platform = PlaywrightNode.hostPlatform();
        assertNotNull(platform);
        var bundled = PlaywrightDriverDir.install(root, new PlaywrightNode.Status(Source.BUNDLED, platform, null));
        assertNotNull(bundled);
        var node = bundled.resolve("node");

        var dir = PlaywrightDriverDir.install(root, new PlaywrightNode.Status(Source.DOWNLOADED, platform, node));

        assertNotNull(dir);
        assertEquals(root, dir.getParent());
        assertNotEquals(bundled, dir);
        assertFalse(Files.exists(dir.resolve("node")));
        assertFalse(PlaywrightNode.operatorDriverDir(dir.toString()));
        assertEquals(files(bundled.resolve("package")), files(dir.resolve("package")));
        var run = new ProcessBuilder(node.toString(), dir.resolve("package/cli.js").toString(), "--version")
                .redirectErrorStream(true).start();
        var out = new String(run.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
        assertTrue(run.waitFor(Duration.ofSeconds(30)));
        assertEquals("Version " + bundled.getFileName().toString().replace("-" + platform, ""), out);
    }

    /** Each file under {@code dir} with its size and whether it may be run. */
    private static List<String> files(Path dir) throws IOException {
        try (var walk = Files.walk(dir)) {
            return walk.filter(Files::isRegularFile).map(f -> "%s %d %s".formatted(dir.relativize(f), f.toFile().length(),
                    Files.isExecutable(f))).sorted().toList();
        }
    }

    @Test
    void noDriverIsInstalledWhereTheOperatorSuppliedOneOrNodeIsMissing() throws IOException {
        for (var source : List.of(Source.PREINSTALLED, Source.MISSING, Source.UNSUPPORTED)) {
            assertNull(PlaywrightDriverDir.install(root, new PlaywrightNode.Status(source, "linux", null)), source.name());
        }
        assertEquals(List.of(), entries());
    }

    @Test
    void concurrentInstallsLeaveOneCopy() throws Exception {
        var start = new CountDownLatch(1);
        Callable<Path> install = () -> {
            start.await();
            return PlaywrightDriverDir.install(root, "k");
        };
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var a = pool.submit(install);
            var b = pool.submit(install);
            start.countDown();
            assertEquals(a.get(), b.get());
        }
        assertEquals(1, entries().size(), "the losing copy is discarded: " + entries());
    }

    @Test
    void theKeyNamesPlaywrightsVersionAndThePlatform() {
        var key = PlaywrightDriverDir.key("mac-arm64");
        assertNotNull(key);
        assertTrue(key.matches("\\d+\\.\\d+\\.\\d+(-[\\w.]+)?-mac-arm64"), key);
    }

    @Test
    void onlyADirectoryJClawDidNotInstallIsAnOperatorsDriver() throws IOException {
        assertFalse(PlaywrightNode.operatorDriverDir(null));
        assertFalse(PlaywrightNode.operatorDriverDir(" "));
        assertTrue(PlaywrightNode.operatorDriverDir(root.toString()));
        assertFalse(PlaywrightNode.operatorDriverDir(PlaywrightDriverDir.install(root, "k").toString()));
    }
}
