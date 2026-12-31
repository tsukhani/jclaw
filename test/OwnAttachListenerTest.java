import com.sun.security.auth.module.UnixSystem;
import jobs.OwnAttachSocketFreshnessJob;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import play.Play;
import play.test.UnitTest;
import services.EventLogger;
import services.OwnAttachListener;
import services.OwnAttachListener.Probe;
import utils.AppClock;
import utils.UnixFileType;

import java.io.File;
import java.io.IOException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributeView;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assumptions.assumeFalse;

/**
 * JF-345: HotSpot's attach listener on Linux, started the way jcmd starts it, so the Main Agent's fence can cover
 * JClaw's socket. Every JVM signaled here is a throwaway the test starts and stops.
 */
class OwnAttachListenerTest extends UnitTest {

    private static final Duration WAIT = Duration.ofSeconds(10);

    private static final String SLEEPER = """
            public class Jf345Sleeper {
                public static void main(String[] args) throws Exception {
                    var limit = new Thread(() -> {
                        // A backstop, not a wait: it ends this throwaway JVM if the test dies before closing its stdin.
                        try { Thread.sleep(120_000); } catch (InterruptedException e) { }
                        Runtime.getRuntime().halt(3);
                    });
                    limit.setDaemon(true);
                    limit.start();
                    System.out.println("ready " + ProcessHandle.current().pid());
                    while (System.in.read() >= 0) { }
                }
            }
            """;

    private record Jvm(Process process, Path log) {
        long pid() {
            return process.pid();
        }
    }

    private Path scratch;
    private final List<Process> started = new ArrayList<>();
    private final List<Path> leftovers = new ArrayList<>();

    @BeforeEach
    void setup() throws IOException {
        scratch = Files.createTempDirectory("jclaw-jf345-");
    }

    @AfterEach
    void teardown() throws Exception {
        for (var process : started) {
            process.getOutputStream().close();
            if (!process.waitFor(Duration.ofSeconds(5))) {
                process.destroyForcibly();
                process.waitFor(Duration.ofSeconds(5));
            }
            leftovers.add(OwnAttachListener.socket(process.pid()));
            leftovers.add(trigger(process.pid()));
        }
        for (var path : leftovers) Files.deleteIfExists(path);
        try (var walk = Files.walk(scratch)) {
            for (var p : walk.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
        }
    }

    private static Path trigger(long pid) {
        return Path.of("/tmp/.attach_pid" + pid);
    }

    private Jvm startJvm(String... flags) throws Exception {
        var source = Files.writeString(scratch.resolve("Jf345Sleeper.java"), SLEEPER);
        var log = scratch.resolve("jvm-" + started.size() + ".log");
        var command = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Xmx64m", "-XX:TieredStopAtLevel=1", "-XX:+UseSerialGC"));
        command.addAll(List.of(flags));
        command.add(source.toString());
        var process = new ProcessBuilder(command).directory(scratch.toFile()).redirectErrorStream(true)
                .redirectOutput(log.toFile()).start();
        started.add(process);
        AwaitFixture.await().untilAsserted(() -> assertTrue(!process.isAlive() || Files.readString(log).startsWith("ready "),
                () -> "the throwaway JVM did not start: " + readLog(log)));
        if (Files.readString(log).startsWith("ready ")) return new Jvm(process, log);
        throw new AssertionError("the throwaway JVM ended before it started: " + Files.readString(log));
    }

    private static String readLog(Path log) {
        try {
            return Files.readString(log);
        } catch (IOException e) {
            return e.toString();
        }
    }

    /** A socket file no process listens on, as a JVM killed before it could remove its own leaves behind. */
    private static void leaveStaleSocket(Path path) throws IOException {
        try (var server = ServerSocketChannel.open(StandardProtocolFamily.UNIX)) {
            server.bind(UnixDomainSocketAddress.of(path));
        }
    }

    private static boolean runsAsRoot() {
        return new UnixSystem().getUid() == 0;
    }

    @Test
    void theProbeTellsAListenerFromAFileFromNothing() throws IOException {
        var path = scratch.resolve("s.sock");
        assertEquals(Probe.ABSENT, OwnAttachListener.probe(path));
        try (var server = ServerSocketChannel.open(StandardProtocolFamily.UNIX)) {
            server.bind(UnixDomainSocketAddress.of(path));
            assertEquals(Probe.ANSWERS, OwnAttachListener.probe(path));
        }
        assertTrue(Files.exists(path));
        assertEquals(Probe.REFUSED, OwnAttachListener.probe(path), "the same socket once nothing listens on it");
        Files.delete(path);
        Files.writeString(path, "");
        assertEquals(Probe.REFUSED, OwnAttachListener.probe(path), "a plain file");
    }

    /** Nothing can say whether a listener holds a socket this process may not write to, nor what a broken link names. */
    @Test
    void aSocketThisProcessMayNotWriteToOrABrokenLinkCannotBeProbed() throws IOException {
        assumeFalse(runsAsRoot(), "root connects to a socket whatever its mode");
        var path = scratch.resolve("s.sock");
        try (var server = ServerSocketChannel.open(StandardProtocolFamily.UNIX)) {
            server.bind(UnixDomainSocketAddress.of(path));
            Files.setPosixFilePermissions(path, Set.of());
            var thrown = assertThrows(IOException.class, () -> OwnAttachListener.probe(path));
            assertEquals(path + " cannot be probed: Permission denied", thrown.getMessage());
        }
        var link = Files.createSymbolicLink(scratch.resolve("link.sock"), scratch.resolve("gone.sock"));
        var thrown = assertThrows(IOException.class, () -> OwnAttachListener.probe(link));
        assertEquals(link + " cannot be probed: No such file or directory", thrown.getMessage());
    }

    private static final FileTime LONG_AGO = FileTime.from(Instant.parse("2026-01-01T00:00:00Z"));
    private static final Instant NOW = Instant.parse("2026-12-05T10:00:00Z");

    private static void age(Path path) throws IOException {
        Files.getFileAttributeView(path, BasicFileAttributeView.class, LinkOption.NOFOLLOW_LINKS)
                .setTimes(LONG_AGO, LONG_AGO, null);
    }

    private static List<FileTime> times(Path path) throws IOException {
        var attributes = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        return List.of(attributes.lastModifiedTime(), attributes.lastAccessTime());
    }

    /** JF-686: a temp cleaner that ages {@code /tmp} by these times keeps a socket the fence covers. */
    @Test
    @EnabledOnOs(OS.LINUX)
    void keepingASocketFreshSetsBothItsTimesAndLeavesItListening() throws IOException {
        var path = scratch.resolve("s.sock");
        try (var server = ServerSocketChannel.open(StandardProtocolFamily.UNIX)) {
            server.bind(UnixDomainSocketAddress.of(path));
            age(path);

            assertTrue(OwnAttachListener.keepFresh(path, FileTime.from(NOW)));

            assertEquals(List.of(FileTime.from(NOW), FileTime.from(NOW)), times(path));
            assertEquals(Probe.ANSWERS, OwnAttachListener.probe(path));
        }
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    void onlyASocketIsKeptFreshNeverAFileNorWhatALinkNames() throws IOException {
        assertFalse(OwnAttachListener.keepFresh(scratch.resolve("absent.sock"), FileTime.from(NOW)));

        var file = Files.writeString(scratch.resolve("plain"), "");
        age(file);
        assertFalse(OwnAttachListener.keepFresh(file, FileTime.from(NOW)));
        assertEquals(List.of(LONG_AGO, LONG_AGO), times(file));

        var target = scratch.resolve("target.sock");
        leaveStaleSocket(target);
        age(target);
        var link = Files.createSymbolicLink(scratch.resolve("link.sock"), target);
        assertFalse(OwnAttachListener.keepFresh(link, FileTime.from(NOW)));
        assertEquals(List.of(LONG_AGO, LONG_AGO), times(target));
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    void theHourlyJobKeepsJclawsOwnSocketFresh() throws Exception {
        var own = OwnAttachListener.own();
        assertEquals(OwnAttachListener.socket(ProcessHandle.current().pid()), own);
        age(own);

        AppClock.runWith(Clock.fixed(NOW, ZoneOffset.UTC), () -> new OwnAttachSocketFreshnessJob().doJob());

        assertEquals(List.of(FileTime.from(NOW), FileTime.from(NOW)), times(own));
        assertEquals(Probe.ANSWERS, OwnAttachListener.probe(own));
    }

    /** The JDK on macOS cannot set a socket's times, so a job that tried would warn every hour. */
    @Test
    @EnabledOnOs(OS.MAC)
    void onMacTheHourlyJobLeavesASocketAtThatPathAlone() throws IOException {
        var path = OwnAttachListener.socket(ProcessHandle.current().pid());
        try (var server = ServerSocketChannel.open(StandardProtocolFamily.UNIX)) {
            server.bind(UnixDomainSocketAddress.of(path));
            assertEquals(List.of(), EventLogger.captureForTest(() -> new OwnAttachSocketFreshnessJob().doJob()));
        } finally {
            Files.deleteIfExists(path);
        }
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    void aJvmWithNoListenerAnswersOnceStartedAndItsTriggerFileIsGone() throws Exception {
        var jvm = startJvm();
        var socket = OwnAttachListener.socket(jvm.pid());
        assertEquals(Path.of("/tmp/.java_pid" + jvm.pid()), socket);
        assertFalse(Files.exists(socket), "the throwaway JVM is not listening yet");

        assertEquals(socket, OwnAttachListener.startListening(jvm.pid(), WAIT));

        assertEquals(Probe.ANSWERS, OwnAttachListener.probe(socket));
        assertFalse(Files.exists(trigger(jvm.pid())));
        assertTrue(jvm.process().isAlive());
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    void aSocketNoListenerHoldsGivesWayToALiveOne() throws Exception {
        var jvm = startJvm();
        var socket = OwnAttachListener.socket(jvm.pid());
        leaveStaleSocket(socket);
        assertEquals(Probe.REFUSED, OwnAttachListener.probe(socket));

        assertEquals(socket, OwnAttachListener.startListening(jvm.pid(), WAIT));

        assertEquals(Probe.ANSWERS, OwnAttachListener.probe(socket));
    }

    /**
     * A JVM that has listened before starts again only where its socket's path is empty, and a bind over a missing
     * socket leaves an empty file there.
     */
    @Test
    @EnabledOnOs(OS.LINUX)
    void aListenerWhoseSocketGaveWayToAFileListensAgain() throws Exception {
        var jvm = startJvm();
        var socket = OwnAttachListener.startListening(jvm.pid(), WAIT);
        Files.delete(socket);
        Files.writeString(socket, "");
        assertEquals(Probe.REFUSED, OwnAttachListener.probe(socket));

        assertEquals(socket, OwnAttachListener.startListening(jvm.pid(), WAIT));

        assertEquals(Probe.ANSWERS, OwnAttachListener.probe(socket));
    }

    /** No second signal: a JVM already listening prints a thread dump for each SIGQUIT it gets. */
    @Test
    @EnabledOnOs(OS.LINUX)
    void aListenerAlreadyUpIsLeftAsItIs() throws Exception {
        var jvm = startJvm();
        var socket = OwnAttachListener.startListening(jvm.pid(), WAIT);
        var inode = Files.getAttribute(socket, "unix:ino");

        assertEquals(socket, OwnAttachListener.startListening(jvm.pid(), WAIT));

        assertEquals(inode, Files.getAttribute(socket, "unix:ino"));
        assertEquals("ready " + jvm.pid(), Files.readString(jvm.log()).strip());
    }

    /**
     * A listener serving one client holds 6 more connections in its queue and turns the next away. Each start of the
     * fence probes, so without telling that from a refusal, the 7th start would remove a live socket, and every
     * running fence's bind with it, then signal the JVM.
     */
    @Test
    @EnabledOnOs(OS.LINUX)
    void aListenerWithAFullQueueKeepsItsSocketAndGetsNoSignal() throws Exception {
        var jvm = startJvm();
        var socket = OwnAttachListener.startListening(jvm.pid(), WAIT);
        var inode = Files.getAttribute(socket, "unix:ino");

        try (var _ = SocketChannel.open(UnixDomainSocketAddress.of(socket))) {
            awaitFullQueue(socket);
            for (int i = 0; i < 10; i++) {
                assertEquals(socket, OwnAttachListener.startListening(jvm.pid(), WAIT), "start " + i);
            }
            awaitFullQueue(socket);
            assertEquals(inode, Files.getAttribute(socket, "unix:ino"));
        }

        assertEquals("ready " + jvm.pid(), Files.readString(jvm.log()).strip(), "no SIGQUIT, so no thread dump");
        AwaitFixture.await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertEquals(Probe.ANSWERS,
                OwnAttachListener.probe(socket), "the listener serves again once its client leaves"));
    }

    /**
     * Probes until the queue turns one away; each probe that gets in fills a place. A wait, because on a busy host the
     * listener takes the client it serves out of the queue only after the queue was full, which frees that place.
     */
    private static void awaitFullQueue(Path socket) {
        AwaitFixture.await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertEquals(Probe.BUSY,
                OwnAttachListener.probe(socket), "the queue never filled"));
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    void aTriggerFileAlreadyThereIsLeftAsFound() throws Exception {
        var jvm = startJvm();
        Files.createFile(trigger(jvm.pid()));

        assertEquals(OwnAttachListener.socket(jvm.pid()), OwnAttachListener.startListening(jvm.pid(), WAIT));

        assertTrue(Files.exists(trigger(jvm.pid())));
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    void aJvmThatNeverListensIsReportedOnceTheWaitIsOver() throws Exception {
        var jvm = startJvm("-XX:+DisableAttachMechanism");

        var thrown = assertThrows(IOException.class,
                () -> OwnAttachListener.startListening(jvm.pid(), Duration.ofSeconds(1)));

        assertEquals("no attach listener answered at /tmp/.java_pid%d within 1 s of SIGQUIT".formatted(jvm.pid()),
                thrown.getMessage());
        assertFalse(Files.exists(trigger(jvm.pid())));
        assertTrue(jvm.process().isAlive(), "the JVM takes the signal and lives");
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    void jclawsOwnSocketAnswers() throws IOException {
        var own = OwnAttachListener.own();

        assertEquals(OwnAttachListener.socket(ProcessHandle.current().pid()), own);
        assertEquals(Probe.ANSWERS, OwnAttachListener.probe(own));
    }

    private static final String OWN = """
            public class Jf345Own {
                public static void main(String[] args) throws Exception {
                    System.out.println("own " + services.OwnAttachListener.own());
                }
            }
            """;

    /**
     * {@link OwnAttachListener#own()} in a throwaway JVM started with {@code flag}, from the class files this JVM
     * compiled: what it printed, its pid shown as {@code <pid>}, and its exit code.
     */
    private List<String> ownIn(String flag) throws Exception {
        var classes = scratch.resolve("classes");
        var names = List.of(OwnAttachListener.class.getName(), UnixFileType.class.getName());
        for (var compiled : Play.classes.all()) {
            if (names.stream().noneMatch(name -> compiled.name.equals(name) || compiled.name.startsWith(name + "$"))) continue;
            var file = classes.resolve(compiled.name.replace('.', '/') + ".class");
            Files.createDirectories(file.getParent());
            Files.write(file, compiled.javaByteCode != null ? compiled.javaByteCode : compiled.enhancedByteCode);
        }
        var jspecify = Path.of(Nullable.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        var source = Files.writeString(scratch.resolve("Jf345Own.java"), OWN);
        var out = scratch.resolve("own.out");
        var process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Xmx64m", "-XX:TieredStopAtLevel=1", "-XX:+UseSerialGC", flag,
                "-cp", classes + File.pathSeparator + jspecify, source.toString())
                .directory(scratch.toFile()).redirectOutput(out.toFile())
                .redirectError(scratch.resolve("own.err").toFile()).start();
        started.add(process);
        assertTrue(process.waitFor(Duration.ofSeconds(60)), "the throwaway JVM did not end");
        var lines = Files.readAllLines(out).stream()
                .map(line -> line.replace(String.valueOf(process.pid()), "<pid>"))
                .collect(Collectors.toCollection(ArrayList::new));
        lines.add("exit " + process.exitValue());
        return lines;
    }

    /** No listener can start under the flag, so the fence binds nothing rather than wait for one and refuse. */
    @Test
    void underDisableAttachMechanismJclawHasNoSocketToCover() throws Exception {
        assertEquals(List.of("own null", "exit 0"), ownIn("-XX:+DisableAttachMechanism"));
    }

    /**
     * Under {@code -Xrs} the JVM leaves SIGQUIT to its default action, so a signal to itself would end it, and HotSpot
     * starts the listener at boot instead.
     */
    @Test
    @EnabledOnOs(OS.LINUX)
    void underReducedSignalUsageJclawSignalsNothingAndCoversTheListenerStartedAtBoot() throws Exception {
        assertEquals(List.of("own /tmp/.java_pid<pid>", "exit 0"), ownIn("-Xrs"));
    }
}
