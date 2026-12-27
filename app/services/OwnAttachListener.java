package services;

import com.sun.management.HotSpotDiagnosticMXBean;
import org.jspecify.annotations.Nullable;
import utils.UnixFileType;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.net.BindException;
import java.net.ConnectException;
import java.net.SocketException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.SocketChannel;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributeView;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.util.List;

/**
 * HotSpot's attach listener on Linux, started the way jcmd starts it. The Main Agent's fence binds {@code /dev/null}
 * over JClaw's own socket (JF-345) and needs the socket in place first: over a missing path bwrap leaves an empty
 * file in the shared {@code /tmp}, which jcmd refuses as not secure, and which the JVM's rename replaces once it
 * does start listening, in front of a fenced command still running (measured).
 *
 * <p>Nothing here removes a socket a listener may still hold. Removing the path on the host detaches every running
 * fence's bind from it, and the listener the JVM then starts would be in their reach.
 */
public final class OwnAttachListener {

    /** HotSpot on Linux binds its socket and looks for its trigger file here, whatever {@code java.io.tmpdir} says. */
    private static final Path HOTSPOT_TEMP = Path.of("/tmp");

    /** jcmd's own default wait for a listener ({@code sun.tools.attach.attachTimeout}). */
    private static final Duration OWN_WAIT = Duration.ofSeconds(10);

    private static final long POLL_MILLIS = 50;

    private OwnAttachListener() {}

    /** What a connection to an attach socket's path finds. */
    public enum Probe {
        /** A listener took the connection. */
        ANSWERS,
        /**
         * A socket that neither took the connection nor refused it. On Linux that is a listener whose queue is full:
         * HotSpot serves one client at a time with a backlog of 5, and while a client such as a {@code GC.heap_dump} or
         * a profiler holds it the kernel turns a non-blocking connect away with EAGAIN, not ECONNREFUSED, once 6 wait
         * (measured with a client that sends nothing).
         */
        BUSY,
        /** A file that refused the connection: a socket no process listens on any longer, or no socket at all. */
        REFUSED,
        /** Nothing at the path. */
        ABSENT;

        /** Whether a listener holds the socket, answering now or once its queue drains. */
        public boolean listening() {
            return this == ANSWERS || this == BUSY;
        }
    }

    /** Where the HotSpot JVM {@code pid} binds its attach socket on Linux. */
    public static Path socket(long pid) {
        return HOTSPOT_TEMP.resolve(".java_pid" + pid);
    }

    /**
     * JClaw's own attach socket, with a listener holding it, started first when none does. Null when none holds it
     * and none can start in this JVM: under {@code -XX:+DisableAttachMechanism}, or under {@code -Xrs}, where SIGQUIT
     * would end the JVM and HotSpot starts its listener at boot instead.
     *
     * @throws IOException with the reason, when the path cannot be probed or the listener does not answer once started
     */
    public static synchronized @Nullable Path own() throws IOException {
        var pid = ProcessHandle.current().pid();
        if (vmFlag("DisableAttachMechanism") || vmFlag("ReduceSignalUsage")) {
            return probe(socket(pid)).listening() ? socket(pid) : null;
        }
        return startListening(pid, OWN_WAIT);
    }

    /**
     * The attach socket of the HotSpot JVM {@code pid}, its listener started when none holds it: a trigger file, then
     * SIGQUIT, which the JVM must catch or die of. A file that refuses the connection goes first, since a JVM that
     * has listened before starts again only where that path is empty.
     *
     * @throws IOException when the path cannot be probed, the signal cannot be sent, or no listener answers within
     *                     {@code wait}
     */
    public static Path startListening(long pid, Duration wait) throws IOException {
        var socket = socket(pid);
        var found = probe(socket);
        if (found.listening()) return socket;
        if (found == Probe.REFUSED) Files.deleteIfExists(socket);
        var trigger = HOTSPOT_TEMP.resolve(".attach_pid" + pid);
        var made = makeTrigger(trigger);
        try {
            var quit = ExecutableProbeSupport.probeCapturing(List.of("/bin/sh", "-c", "kill -QUIT " + pid), "");
            if (!quit.available()) throw new IOException("SIGQUIT could not be sent: " + quit.reason());
            for (long waited = 0; waited <= wait.toMillis(); waited += POLL_MILLIS) {
                if (probe(socket).listening()) {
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
     * Sets the access and modification times of the socket at {@code socket} to {@code now}, so systemd-tmpfiles, which
     * ages {@code /tmp} by them, keeps it (JF-686): its live-socket check reads {@code /proc/net/unix}, which lists the
     * socket under the name HotSpot bound before its rename, and nothing else touches its times. Removing it would
     * detach every running fence's bind. Anything else at the path, a link included, is left alone. Linux only: the JDK
     * on macOS opens a file to set its times, which a socket refuses.
     *
     * @return whether a socket was there and its times were set
     */
    public static boolean keepFresh(Path socket, FileTime now) throws IOException {
        try {
            if (UnixFileType.of(socket) != UnixFileType.SOCKET) return false;
        } catch (NoSuchFileException _) {
            return false;
        }
        Files.getFileAttributeView(socket, BasicFileAttributeView.class, LinkOption.NOFOLLOW_LINKS).setTimes(now, now, null);
        return true;
    }

    /**
     * What a connection to {@code socket} finds. Not blocking, since a listener whose queue is full would hold a
     * blocking connect until it took one.
     *
     * @throws IOException when the path is there and the connection fails for any other reason, such as a socket
     *                     this process may not write to: nothing can then say whether a listener holds it
     */
    public static Probe probe(Path socket) throws IOException {
        try (var channel = SocketChannel.open(StandardProtocolFamily.UNIX)) {
            channel.configureBlocking(false);
            return channel.connect(UnixDomainSocketAddress.of(socket)) ? Probe.ANSWERS : Probe.BUSY;
        } catch (ConnectException _) {
            return Probe.REFUSED;
        } catch (BindException e) {
            throw unprobed(socket, e);
        } catch (SocketException e) {
            UnixFileType type;
            try {
                type = UnixFileType.of(socket);
            } catch (NoSuchFileException _) {
                return Probe.ABSENT;
            }
            // macOS refuses a connection to a plain file with ENOTSOCK where Linux says ECONNREFUSED.
            return switch (type) {
                case SOCKET -> Probe.BUSY;
                case OTHER -> Probe.REFUSED;
                case SYMBOLIC_LINK -> throw unprobed(socket, e);
            };
        }
    }

    private static IOException unprobed(Path socket, SocketException e) {
        return new IOException("%s cannot be probed: %s".formatted(socket, e.getMessage()), e);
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
            Thread.sleep(Duration.ofMillis(POLL_MILLIS));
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
