package services.browser;

import com.google.gson.JsonParser;
import com.microsoft.playwright.impl.driver.jar.DriverJar;
import org.jspecify.annotations.Nullable;
import play.Play;
import services.EventLogger;

import java.io.IOException;
import java.io.InputStreamReader;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Stream;

/**
 * A persistent copy of the Playwright driver for {@code playwright.cli.dir} to name. Left to itself, Playwright unpacks
 * the driver (~130 MB with its Node) into a new temp directory on each JVM's first launch and removes it only through
 * deleteOnExit, which never runs in a JVM that is force-killed. The temp directory is also open to agents, and the driver
 * runs outside their sandbox (JF-1748), so nothing here falls back to it.
 */
public final class PlaywrightDriverDir {

    private PlaywrightDriverDir() {}

    /** Read by Playwright once, when the JVM's first {@code Playwright.create} builds its driver. */
    public static final String CLI_DIR_PROPERTY = "playwright.cli.dir";

    /** Where Playwright unpacks a driver no {@link #CLI_DIR_PROPERTY} names, in place of the temp directory. */
    public static final String UNPACK_DIR_PROPERTY = "playwright.driver.tmpdir";

    private static final String MARKER = ".jclaw-driver";
    private static final String PACKAGE = "driver/package";

    // DriverJar borrows an already-open jar FileSystem and its opener closes it, so two extractions
    // in one JVM fail with ClosedFileSystemException.
    private static final ReentrantLock EXTRACT_LOCK = new ReentrantLock();

    public static Path root() {
        return Play.applicationPath.toPath().resolve("data").resolve("playwright-driver");
    }

    /**
     * Point Playwright at the persistent copy. A driver or a Node the operator supplied is left to Playwright, which then
     * unpacks what it lacks under {@link #root()}, as it does after a failed install.
     */
    public static void pin() {
        if (System.getProperty(CLI_DIR_PROPERTY) != null) return;
        if (System.getProperty(UNPACK_DIR_PROPERTY) == null) System.setProperty(UNPACK_DIR_PROPERTY, root().toString());
        try {
            var dir = install(root(), BrowserSetup.driver());
            if (dir != null) System.setProperty(CLI_DIR_PROPERTY, dir.toString());
            else Files.createDirectories(root());
        } catch (IOException e) {
            EventLogger.warn("tool", "Could not install the Playwright driver under %s, so Playwright unpacks one there itself: %s"
                    .formatted(root(), e.getMessage()));
        }
    }

    /** The options that have another JVM, Playwright's own installer, run the driver {@link #pin()} chose. */
    public static List<String> jvmOptions() {
        return Stream.of(CLI_DIR_PROPERTY, UNPACK_DIR_PROPERTY).filter(name -> System.getProperty(name) != null)
                .map(name -> "-D" + name + "=" + System.getProperty(name)).toList();
    }

    /**
     * The driver {@code status} calls for, installed under {@code root}: with driver-bundle's Node, or without one where
     * Node is a download, which Playwright is told of apart. Null for any other source, and on a platform with no build.
     */
    public static @Nullable Path install(Path root, PlaywrightNode.Status status) throws IOException {
        var key = status.platform() == null ? null : key(status.platform());
        if (key == null) return null;
        return switch (status.source()) {
            case BUNDLED -> install(root, key);
            // Another folder than the bundled one's: a copy without a Node must never stand in for one with it.
            case DOWNLOADED -> install(root, key + "-package", PlaywrightDriverDir::unpackPackage);
            case PREINSTALLED, MISSING, UNSUPPORTED -> null;
        };
    }

    /** Whether {@code dir} is a copy this class installed, rather than a driver an operator supplied. */
    public static boolean isManaged(Path dir) {
        return Files.isRegularFile(dir.resolve(MARKER));
    }

    /**
     * Install the driver under {@code root} as {@code key}, once, and return its directory. JVMs that
     * share {@code root} each stage a copy and rename it into place; the first rename wins.
     */
    public static Path install(Path root, String key) throws IOException {
        return install(root, key, DriverJar::installDriverTo);
    }

    private interface Unpack {
        void into(Path dir) throws IOException, URISyntaxException;
    }

    private static Path install(Path root, String key, Unpack unpack) throws IOException {
        var target = root.resolve(key);
        if (isManaged(target)) return target;
        Files.createDirectories(root);
        var staging = Files.createTempDirectory(root, ".staging-");
        try {
            EXTRACT_LOCK.lock();
            try {
                unpack.into(staging);
            } finally {
                EXTRACT_LOCK.unlock();
            }
            Files.createFile(staging.resolve(MARKER));
            moveIntoPlace(staging, target);
            return target;
        } catch (URISyntaxException e) {
            throw new IOException(e);
        } finally {
            deleteTree(staging);
        }
    }

    /** {@link DriverJar#installDriverTo} fails without driver-bundle's Node on the classpath, so this unpacks the rest. */
    private static void unpackPackage(Path dir) throws IOException, URISyntaxException {
        var jar = Path.of(DriverJar.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        try (var fs = FileSystems.newFileSystem(jar); var entries = Files.walk(fs.getPath(PACKAGE))) {
            for (var entry : entries.toList()) {
                var target = dir.resolve("package").resolve(fs.getPath(PACKAGE).relativize(entry).toString());
                if (Files.isDirectory(entry)) {
                    Files.createDirectories(target);
                } else {
                    Files.copy(entry, target);
                    // The files DriverJar marks executable.
                    var name = target.getFileName().toString();
                    if ((name.endsWith(".sh") || !name.contains(".")) && !target.toFile().setExecutable(true)) {
                        throw new IOException("could not mark " + target + " executable");
                    }
                }
            }
        }
    }

    // A JVM that loses the rename finds the winner's copy in place and uses it.
    private static void moveIntoPlace(Path staging, Path target) throws IOException {
        try {
            Files.move(staging, target, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            if (!isManaged(target)) throw e;
        }
    }

    /** Playwright's version and the platform, so an upgrade installs beside a copy a running JVM may hold. */
    public static @Nullable String key(String platform) {
        var in = ClassLoader.getSystemClassLoader().getResourceAsStream(PACKAGE + "/package.json");
        if (in == null) return null;
        try (var reader = new InputStreamReader(in, StandardCharsets.UTF_8)) {
            return JsonParser.parseReader(reader).getAsJsonObject().get("version").getAsString() + "-" + platform;
        } catch (IOException | RuntimeException _) {
            return null;
        }
    }

    private static void deleteTree(Path dir) throws IOException {
        if (!Files.exists(dir)) return;
        try (Stream<Path> walk = Files.walk(dir)) {
            for (var p : walk.sorted(Comparator.reverseOrder()).toList()) Files.delete(p);
        }
    }
}
