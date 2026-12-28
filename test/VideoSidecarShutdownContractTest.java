import com.google.gson.JsonParser;
import okhttp3.Request;
import okhttp3.RequestBody;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import play.Play;
import play.test.UnitTest;
import services.LocalSidecarDaemon;
import utils.HttpFactories;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;

/**
 * The video sidecar's {@code POST /shutdown} contract, asked of serve.py's own Handler in an interpreter of its own,
 * because an accepted shutdown ends the process.
 */
class VideoSidecarShutdownContractTest extends UnitTest {

    private static final String TOKEN = "test-token";
    private static final String LISTENING = "PORT:";

    /**
     * Serves the Handler for the "ltx" engine and prints its port. Mode "rendering" has a job in progress, and
     * "stays" keeps the process past an accepted shutdown, so what it still answers can be asked. No job runs.
     */
    private static final String SCRIPT = """
            import sys, tempfile
            sys.path.insert(0, sys.argv[1])
            import serve
            from http.server import ThreadingHTTPServer

            serve.Handler.token = sys.argv[3]
            serve.run_job = lambda *a: None
            state = serve.State("ltx", tempfile.gettempdir(), 0)
            state.vram = lambda: (1000.0, 1000.0, "cuda")
            if sys.argv[2] == "rendering":
                state.busy = "job-1"
            if sys.argv[2] == "stays":
                serve.os._exit = lambda code: None
            srv = ThreadingHTTPServer(("127.0.0.1", 0), lambda *a, **k: serve.Handler(*a, state=state, **k))
            print("PORT:%d" % srv.server_address[1], flush=True)
            srv.serve_forever()
            """;

    private Process sidecar;
    private int port;
    private String baseUrl;

    @AfterEach
    void tearDown() {
        if (sidecar != null) sidecar.destroyForcibly();
    }

    @Test
    void anAuthorizedShutdownAnswers200AndEndsTheProcess() throws Exception {
        start("idle");

        assertEquals(new Answer(200, "{\"status\": \"bye\"}"), post("/shutdown", TOKEN));

        assertTrue(sidecar.waitFor(Duration.ofSeconds(10)), "the sidecar outlived its shutdown");
        assertEquals(0, sidecar.exitValue());
    }

    @Test
    void aShutdownWithoutTheTokenIsRefusedAndTheSidecarKeepsRunning() throws Exception {
        start("idle");
        var refused = new Answer(401, "{\"error\": \"missing or invalid X-Sidecar-Token\"}");

        assertEquals(refused, post("/shutdown", null));
        assertEquals(refused, post("/shutdown", "wrong"));

        assertFalse(sidecar.waitFor(Duration.ofSeconds(1)), "a refused shutdown must not end the process");
        assertEquals("ltx", servedEngine());
    }

    @Test
    void aShutdownDuringARenderIsRefusedAndTheRenderGoesOn() throws Exception {
        start("rendering");

        assertEquals(new Answer(409, "{\"error\": \"busy\", \"active_job_id\": \"job-1\"}"), post("/shutdown", TOKEN));

        assertFalse(sidecar.waitFor(Duration.ofSeconds(1)), "a refused shutdown must not end the process");
        assertEquals("ltx", servedEngine());
    }

    @Test
    void noJobStartsOnceAShutdownIsAccepted() throws Exception {
        start("stays");
        assertEquals(200, post("/shutdown", TOKEN).status());

        assertEquals(409, post("/jobs", TOKEN).status());
    }

    @Test
    void theDaemonEvictsASidecarOnAnotherEngineAndLeavesOneOnTheSameEngineAlone() throws Exception {
        var token = daemonOn(0).authToken();
        start("idle", token);
        var daemon = daemonOn(port);

        daemon.evictOther("ltx");
        assertFalse(sidecar.waitFor(Duration.ofSeconds(1)), "the engine asked for must keep running");

        daemon.evictOther("wan-5b");
        assertTrue(sidecar.waitFor(Duration.ofSeconds(1)), "evictOther returned while the sidecar was still up");
    }

    /** Its token depends on the display name alone, so the port may come after it. */
    private static LocalSidecarDaemon daemonOn(int port) {
        return new LocalSidecarDaemon(new LocalSidecarDaemon.Config(
                "sidecar/video", "data/none", "test.sidecar.jf1134", port, 5,
                "test", "test-sidecar", "test video sidecar", "test feature", "hint", RuntimeException::new));
    }

    private record Answer(int status, String body) {}

    private void start(String mode) throws IOException {
        start(mode, TOKEN);
    }

    private void start(String mode, String token) throws IOException {
        var dir = new File(Play.applicationPath, "sidecar/video");
        assertTrue(new File(dir, "serve.py").isFile(), "sidecar/video has moved or gone");
        sidecar = new ProcessBuilder(List.of("python3", "-c", SCRIPT, dir.getAbsolutePath(), mode, token))
                .redirectErrorStream(true).start();
        var out = new BufferedReader(new InputStreamReader(sidecar.getInputStream(), StandardCharsets.UTF_8));
        var line = out.readLine();
        assertTrue(line != null && line.startsWith(LISTENING), "the sidecar did not start: " + line);
        port = Integer.parseInt(line.substring(LISTENING.length()));
        baseUrl = "http://127.0.0.1:" + port;
    }

    private Answer post(String path, String token) throws IOException {
        var request = new Request.Builder().url(baseUrl + path).post(RequestBody.create(new byte[0]));
        if (token != null) request.header(LocalSidecarDaemon.AUTH_HEADER, token);
        try (var response = HttpFactories.general().newCall(request.build()).execute()) {
            return new Answer(response.code(), response.body().string());
        }
    }

    private String servedEngine() throws IOException {
        var request = new Request.Builder().url(baseUrl + "/health").header(LocalSidecarDaemon.AUTH_HEADER, TOKEN);
        try (var response = HttpFactories.general().newCall(request.build()).execute()) {
            return JsonParser.parseString(response.body().string()).getAsJsonObject().get("model").getAsString();
        }
    }
}
