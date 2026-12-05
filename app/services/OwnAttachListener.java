package services;

import com.sun.management.HotSpotDiagnosticMXBean;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.SocketChannel;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

/**
 * HotSpot's attach listener on Linux, started the way jcmd starts it. The Main Agent's fence binds {@code /dev/null}
 * over JClaw's own socket (JF-345) and needs the socket in place first: over a missing path bwrap leaves an empty
 * file in the shared {@code /tmp}, which jcmd refuses as not secure, and which the JVM's rename replaces once it
 * does start listening, in front of a fenced command still running (measured).
 */
public final class OwnAttachListener {

    /** HotSpot on Linux binds its socket and looks for its trigger file here, whatever {@code java.io.tmpdir} says. */
    private static final Path HOTSPOT_TEMP = Path.of("/tmp");

    /** jcmd's own default wait for a listener ({@code sun.tools.attach.attachTimeout}). */
    private static final Duration OWN_WAIT = Duration.ofSeconds(10);

    private static final long POLL_MILLIS = 50;

    private OwnAttachListener() {}

    /** Where the HotSpot JVM {@code pid} binds its attach socket on Linux. */
    public static Path socket(long pid) {
        return HOTSPOT_TEMP.resolve(".java_pid" + pid);
    }

    /**
     * JClaw's own attach socket, with a listener answering on it, started first when none does. Null when no
     * listener can start in this JVM and none answers: under {@code -XX:+DisableAttachMechanism}, or under
     * {@code -Xrs}, where SIGQUIT would end the JVM.
     *
     * @throws IOException with the reason, when the listener does not answer once started
     */
    public static synchronized @Nullable Path own() throws IOException {
        var pid = ProcessHandle.current().pid();
        if (vmFlag("DisableAttachMechanism") || vmFlag("ReduceSignalUsage")) {
            return answers(socket(pid)) ? socket(pid) : null;
        }
        return startListening(pid, OWN_WAIT);
    }

    /**
     * The attach socket of the HotSpot JVM {@code pid}, its listener started when none answers: a trigger file, then
     * SIGQUIT, which the JVM must catch or die of. Whatever is at the socket's path with no listener behind it goes
     * first, since a JVM that has listened before starts again only where that path is empty.
     *
     * @throws IOException when the signal cannot be sent, or no listener answers within {@code wait}
     */
    public static Path startListening(long pid, Duration wait) throws IOException {
        var socket = socket(pid);
        if (answers(socket)) return socket;
        Files.deleteIfExists(socket);
        var trigger = HOTSPOT_TEMP.resolve(".attach_pid" + pid);
        var made = makeTrigger(trigger);
        try {
            var quit = ExecutableProbeSupport.probeCapturing(List.of("/bin/sh", "-c", "kill -QUIT " + pid), "");
            if (!quit.available()) throw new IOException("SIGQUIT could not be sent: " + quit.reason());
            for (long waited = 0; waited <= wait.toMillis(); waited += POLL_MILLIS) {
                if (answers(socket)) {
                    EventLogger.info("tool", "Started the attach listener of JVM %d at %s".formatted(pid, socket));
                    return socket;
                }
                pause();
            }
        } finally {
            if (made) Files.deleteIfExists(trigger);
        }
        throw new IOException("no attach listener answered at %s within %d s of SIGQUIT".formatted(socket, wait.toSeconds()));
    }

    /**
     * Whether a listener takes a connection at {@code socket}: a socket no process listens on refuses it. Not
     * blocking, since a listener whose queue is full would hold a blocking connect until it took one.
     */
    public static boolean answers(Path socket) {
        try (var channel = SocketChannel.open(StandardProtocolFamily.UNIX)) {
            channel.configureBlocking(false);
            channel.connect(UnixDomainSocketAddress.of(socket));
            return true;
        } catch (IOException _) {
            return false;
        }
    }

    /** jcmd's trigger file; false when one was already there, which is left as found. */
    private static boolean makeTrigger(Path trigger) throws IOException {
        try {
            Files.createFile(trigger);
            return true;
        } catch (FileAlreadyExistsException _) {
            return false;
        }
    }

    private static void pause() throws IOException {
        try {
            Thread.sleep(POLL_MILLIS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted while waiting for the attach listener", e);
        }
    }

    private static boolean vmFlag(String name) {
        try {
            var bean = ManagementFactory.getPlatformMXBean(HotSpotDiagnosticMXBean.class);
            return bean != null && "true".equals(bean.getVMOption(name).getValue());
        } catch (IllegalArgumentException _) {
            return false;
        }
    }
}
