import okhttp3.Request;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import utils.HttpFactories;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.UnknownHostException;

/** Every test's calls are judged by {@link OutsideCallGuard}: these make each kind and read what it would fail with. */
class OutsideCallGuardTest extends UnitTest {

    /** What the guard fails the running test with, or "" for nothing; reading it takes the calls, so this test passes. */
    private static String verdict() throws ReflectiveOperationException {
        try {
            ClassLoader.getSystemClassLoader().loadClass(OutsideCallGuard.class.getName()).getMethod("failOnCalls").invoke(null);
            return "";
        } catch (InvocationTargetException e) {
            return e.getCause().getMessage();
        }
    }

    private static void dial(String address, int port) throws IOException {
        try (var socket = new Socket()) {
            socket.connect(new InetSocketAddress(InetAddress.ofLiteral(address), port), 1000);
        }
    }

    @Test
    void aSwallowedRequestToAnOutsideHostFailsTheTestByName() throws Exception {
        var request = new Request.Builder().url("https://jclaw-guard.com/").build();
        assertThrows(UnknownHostException.class, () -> HttpFactories.general().newCall(request).execute());

        var lines = verdict().lines().toList();
        assertEquals("Refused 1 call(s) to a host outside this machine. Give the code a stand-in (HttpFactories.runWith,"
                + " a MockWebServer, MockTelegramServer) or, for a class whose purpose is the real service, declare"
                + " @ContactsOutsideHosts. A call this test does not make was left running by a class before it in this"
                + " JVM, which logs/test-class-placement.tsv lists:", lines.getFirst());
        assertEquals(2, lines.size(), lines.toString());
        assertTrue(lines.getLast().startsWith("  jclaw-guard.com [during OutsideCallGuardTest."
                + "aSwallowedRequestToAnOutsideHostFailsTheTestByName(), thread "), lines.getLast());
    }

    @Test
    void askingForTheSameNameAgainIsRefusedAgain() throws Exception {
        for (int i = 0; i < 2; i++) {
            assertThrows(UnknownHostException.class, () -> InetAddress.getByName("jclaw-guard.com"));
            assertEquals(2, verdict().lines().count(), "attempt " + i);
        }
    }

    @Test
    void anOutsideAddressIsRefusedToo() throws Exception {
        for (var address : new String[] {"192.168.250.250", "2606:4700:4700:0:0:0:0:1111"}) {
            assertThrows(IOException.class, () -> dial(address, 443));
            var call = verdict().lines().toList().getLast();
            assertTrue(call.startsWith("  " + address + ":443 [during "), call);
            assertTrue(call.contains("from OutsideCallGuardTest.dial("), call);
        }
    }

    @Test
    void thisMachineAnswersAndReservedNamesAndAddressesOnlyFail() throws Exception {
        try (var here = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            dial("127.0.0.1", here.getLocalPort());
        }
        assertTrue(InetAddress.getByName("localhost").isLoopbackAddress());
        assertThrows(UnknownHostException.class, () -> InetAddress.getByName("jclaw.invalid"));
        assertThrows(IOException.class, () -> dial("192.0.2.10", 443));

        assertEquals("", verdict());
    }
}
