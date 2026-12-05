import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import play.test.UnitTest;
import services.OwnAttachListener;

import java.io.IOException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.ServerSocketChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.TimeUnit;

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

    /** A throwaway JVM, and the file its output goes to. */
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

    @Test
    void answersOnlyWhereAListenerTakesTheConnection() throws IOException {
        var path = scratch.resolve("s.sock");
        assertFalse(OwnAttachListener.answers(path), "nothing there");
        try (var server = ServerSocketChannel.open(StandardProtocolFamily.UNIX)) {
            server.bind(UnixDomainSocketAddress.of(path));
            assertTrue(OwnAttachListener.answers(path), "a listening socket");
        }
        assertTrue(Files.exists(path));
        assertFalse(OwnAttachListener.answers(path), "the same socket once nothing listens on it");
        Files.delete(path);
        Files.writeString(path, "");
        assertFalse(OwnAttachListener.answers(path), "a plain file");
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    void aJvmWithNoListenerAnswersOnceStartedAndItsTriggerFileIsGone() throws Exception {
        var jvm = startJvm();
        var socket = OwnAttachListener.socket(jvm.pid());
        assertEquals(Path.of("/tmp/.java_pid" + jvm.pid()), socket);
        assertFalse(Files.exists(socket), "the throwaway JVM is not listening yet");

        assertEquals(socket, OwnAttachListener.startListening(jvm.pid(), WAIT));

        assertTrue(OwnAttachListener.answers(socket));
        assertFalse(Files.exists(trigger(jvm.pid())));
        assertTrue(jvm.process().isAlive());
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    void aSocketNoListenerHoldsGivesWayToALiveOne() throws Exception {
        var jvm = startJvm();
        var socket = OwnAttachListener.socket(jvm.pid());
        leaveStaleSocket(socket);
        assertFalse(OwnAttachListener.answers(socket));

        assertEquals(socket, OwnAttachListener.startListening(jvm.pid(), WAIT));

        assertTrue(OwnAttachListener.answers(socket));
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
        assertFalse(OwnAttachListener.answers(socket));

        assertEquals(socket, OwnAttachListener.startListening(jvm.pid(), WAIT));

        assertTrue(OwnAttachListener.answers(socket));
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
        assertTrue(OwnAttachListener.answers(own));
    }
}
