import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import play.Play;
import play.test.UnitTest;
import services.OwnAttachListener;
import services.OwnAttachListener.Probe;
import utils.UnixFileType;

import java.io.IOException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assumptions.assumeFalse;

/**
 * JF-345: HotSpot's attach listener on Linux, started the way jcmd starts it, so the Main Agent's fence can cover
 * JClaw's socket. Every JVM signalled here is a throwaway the test starts and stops.
 */
class OwnAttachListenerTest extends UnitTest {

    private static final Duration WAIT = Duration.ofSeconds(10);

    private static final String SLEEPER = """
            public class Jf345Sleeper {
                public static void main(String[] args) throws Exception {
                    var limit = new Thread(() -> {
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
            if (!process.waitFor(5, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                process.waitFor(5, TimeUnit.SECONDS);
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
        for (int i = 0; i < 600 && process.isAlive(); i++) {
            if (Files.readString(log).startsWith("ready ")) return new Jvm(process, log);
            Thread.sleep(50);
        }
        throw new AssertionError("the throwaway JVM did not start: " + Files.readString(log));
    }

    /** A socket file no process listens on, as a JVM killed before it could remove its own leaves behind. */
    private static void leaveStaleSocket(Path path) throws IOException {
        try (var server = ServerSocketChannel.open(StandardProtocolFamily.UNIX)) {
            server.bind(UnixDomainSocketAddress.of(path));
        }
    }

    private static boolean runsAsRoot() {
        return new com.sun.security.auth.module.UnixSystem().getUid() == 0;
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

        try (var silent = SocketChannel.open(UnixDomainSocketAddress.of(socket))) {
            for (int i = 0; i < 10; i++) {
                assertEquals(socket, OwnAttachListener.startListening(jvm.pid(), WAIT), "start " + i);
            }
            assertEquals(Probe.BUSY, OwnAttachListener.probe(socket), "the queue is full, or this test proves nothing");
            assertEquals(inode, Files.getAttribute(socket, "unix:ino"));
        }

        assertEquals("ready " + jvm.pid(), Files.readString(jvm.log()).strip(), "no SIGQUIT, so no thread dump");
        var drained = OwnAttachListener.probe(socket);
        for (int i = 0; i < 200 && drained != Probe.ANSWERS; i++) {
            Thread.sleep(50);
            drained = OwnAttachListener.probe(socket);
        }
        assertEquals(Probe.ANSWERS, drained, "the listener serves again once its client leaves");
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
        var jspecify = Path.of(org.jspecify.annotations.Nullable.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        var source = Files.writeString(scratch.resolve("Jf345Own.java"), OWN);
        var out = scratch.resolve("own.out");
        var process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Xmx64m", "-XX:TieredStopAtLevel=1", "-XX:+UseSerialGC", flag,
                "-cp", classes + java.io.File.pathSeparator + jspecify, source.toString())
                .directory(scratch.toFile()).redirectOutput(out.toFile())
                .redirectError(scratch.resolve("own.err").toFile()).start();
        started.add(process);
        assertTrue(process.waitFor(60, TimeUnit.SECONDS), "the throwaway JVM did not end");
        var lines = new ArrayList<String>();
        for (var line : Files.readAllLines(out)) lines.add(line.replace(String.valueOf(process.pid()), "<pid>"));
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
