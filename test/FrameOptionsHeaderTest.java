import org.junit.jupiter.api.Test;
import play.Play;
import play.test.FunctionalTest;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;

/**
 * Who may frame a page, as a browser reads it off the wire: the fork adds its default headers in the server, after the
 * response a test request returns.
 */
class FrameOptionsHeaderTest extends FunctionalTest {

    @Test
    void noPageMayBeFramedUnlessItSaysSo() throws Exception {
        var answer = getOverHttp("/api/status", "");

        assertEquals(200, answer.statusCode(), answer.body());
        assertEquals(List.of("DENY"), answer.headers().allValues("X-Frame-Options"));
    }

    @Test
    void anMcpAppViewIsLeftToJclawsOwnPagesToFrame() throws Exception {
        AuthFixture.seedAdminPassword("changeme");
        var login = POST("/api/auth/login", "application/json", "{\"username\": \"admin\", \"password\": \"changeme\"}");
        assertIsOk(login);

        var answer = getOverHttp("/api/mcp-servers/view?server=none&uri=ui://page.html",
                "PLAY_SESSION=" + login.cookies.get("PLAY_SESSION").value);

        assertEquals("A view page opens only inside the chat.", answer.body());
        assertEquals(List.of("SAMEORIGIN"), answer.headers().allValues("X-Frame-Options"));
    }

    private static HttpResponse<String> getOverHttp(String path, String cookie) throws Exception {
        var request = HttpRequest.newBuilder(
                URI.create("http://127.0.0.1:" + Play.configuration.getProperty("http.port") + path)).GET();
        if (!cookie.isEmpty()) request.header("Cookie", cookie);
        try (var client = HttpClient.newHttpClient()) {
            return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        }
    }
}
