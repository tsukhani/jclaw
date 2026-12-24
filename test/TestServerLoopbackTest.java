import org.junit.jupiter.api.Test;
import play.Play;
import play.test.UnitTest;

import java.net.BindException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

/**
 * JF-1379: the test JVM's server listens on 127.0.0.1 alone. On every address, as it listened before, macOS let a
 * socket another process bound to 127.0.0.1 at the same port sit beside it and take the connections the tests make to
 * 127.0.0.1: a Claude Code session's local server answered DatabaseCardReadoutBrowserTest's login with its own
 * {@code not found}.
 */
class TestServerLoopbackTest extends UnitTest {

    private static int serverPort() {
        return Integer.parseInt(Play.configuration.getProperty("http.port"));
    }

    @Test
    void noOtherSocketCanTakeLoopbackAtTheTestServersPort() throws Exception {
        try (var other = new ServerSocket()) {
            // Node, as Claude Code runs on, sets SO_REUSEADDR on every listening socket.
            other.setReuseAddress(true);
            var loopback = new InetSocketAddress(InetAddress.getLoopbackAddress(), serverPort());

            assertThrows(BindException.class, () -> other.bind(loopback));
        }
    }

    @Test
    void theTestServerAnswersOnLoopback() throws Exception {
        try (var client = HttpClient.newHttpClient()) {
            var status = client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + serverPort() + "/api/status"))
                    .GET().build(), HttpResponse.BodyHandlers.ofString());

            assertEquals(200, status.statusCode(), status.body());
        }
    }
}
