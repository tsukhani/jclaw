import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import play.Play;
import play.test.UnitTest;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * Runs jclaw.sh's {@code do_loadtest} under the script's own {@code set -euo pipefail} in /bin/bash, 3.2 on macOS,
 * against a server stood in for at the process boundary: a {@code curl} on the PATH that answers the backend probe and
 * then the run's report. What it prints after the report's JSON, and its exit status, are what an operator reads
 * (JF-1450).
 */
class LoadtestCommandScriptTest extends UnitTest {

    private static final List<String> FUNCTIONS = List.of("secret_var_name", "load_env_file", "do_loadtest");
    private static final String TIP = "==> Tip: GET /api/metrics/latency for per-segment histograms";
    /** As the report's JSON carries it, its quotes escaped. */
    private static final String PROVIDER_500 =
            "jf1450-cli failed: HTTP 500: {\\\"error\\\":{\\\"message\\\":\\\"down\\\"}}";

    @TempDir Path home;
    @TempDir Path tmp;

    private record Run(int exit, List<String> afterTheReport) {}

    @BeforeEach
    void layOutACheckoutAndAServer() throws IOException {
        Files.writeString(Files.createDirectories(home.resolve("conf")).resolve("application.conf"),
                "application.secret=${PLAY_SECRET}\n");
        executable(tmp.resolve("bin/curl"), """
                #!/bin/sh
                for arg in "$@"; do
                    if [ "$arg" = POST ]; then cat "$STUB_REPORT"; printf '\\n200'; exit 0; fi
                done
                printf 200
                """);
    }

    @Test
    void aRunWhoseEveryMeasuredTurnFailedSaysWhereItFirstFailedCountsTheRefusalsAndExitsOne() throws Exception {
        var run = loadtest(report("""
                "totalRequests":3,"successCount":0,"errorCount":3,"firstFailure":"%s",
                "firstFailureIn":"the warmup turn","breakerRefusedCount":3""".formatted(PROVIDER_500)));

        assertEquals(new Run(1, List.of("",
                "3 of 3 measured turns failed. The first failure, in the warmup turn: "
                        + "jf1450-cli failed: HTTP 500: {\"error\":{\"message\":\"down\"}}",
                "3 of them ended on a refusal by an open circuit breaker, not on an answer from the provider.",
                "", TIP,
                "Error: every measured turn failed, so the run measured nothing.")), run);
    }

    @Test
    void aRunWithAllButOneMeasuredTurnFailedSaysWhyAndExitsZero() throws Exception {
        var run = loadtest(report("""
                "totalRequests":3,"successCount":1,"errorCount":2,"firstFailure":"%s",
                "firstFailureIn":"measured turn 2","breakerRefusedCount":0""".formatted(PROVIDER_500)));

        assertEquals(new Run(0, List.of("",
                "2 of 3 measured turns failed. The first failure, in measured turn 2: "
                        + "jf1450-cli failed: HTTP 500: {\"error\":{\"message\":\"down\"}}",
                "", TIP)), run);
    }

    @Test
    void aRunWhoseTurnsAllSucceededPrintsNoFailureAndExitsZero() throws Exception {
        var run = loadtest(report("\"totalRequests\":3,\"successCount\":3,\"errorCount\":0,\"breakerRefusedCount\":0"));

        assertEquals(new Run(0, List.of("", TIP)), run);
    }

    @Test
    void aCompareWhoseBaselineRunFailedEveryTurnExitsOneThoughItsTurnRunSucceeded() throws Exception {
        var baseline = "{\"path\":\"stream\",\"totalRequests\":2,\"successCount\":0,\"errorCount\":2,"
                + "\"firstFailure\":\"POST /api/chat/stream answered 500 internal_error\","
                + "\"firstFailureIn\":\"the warmup turn\",\"breakerRefusedCount\":0,\"queuedCount\":0}";
        var run = loadtest("{\"path\":\"turn\",\"totalRequests\":2,\"successCount\":2,\"errorCount\":0,"
                + "\"breakerRefusedCount\":0,\"queuedCount\":0,\"baseline\":" + baseline + "}");

        assertEquals(new Run(1, List.of("",
                "2 of 2 measured turns failed (stream run). The first failure, in the warmup turn: "
                        + "POST /api/chat/stream answered 500 internal_error",
                "", TIP,
                "Error: every measured turn failed, so the run measured nothing.")), run);
    }

    // --- helpers ---

    /** A one-run report as the server answers it, on one line, {@code fields} after its path. */
    private static String report(String fields) {
        return "{\"path\":\"turn\"," + fields.replace("\n", "") + ",\"queuedCount\":0}";
    }

    private Run loadtest(String report) throws Exception {
        Files.writeString(tmp.resolve("report.json"), report);
        var script = Files.readString(Path.of(Play.applicationPath.getAbsolutePath()).resolve("jclaw.sh"));
        var harness = new StringBuilder("""
                set -euo pipefail
                SCRIPT_DIR='%s'
                BACKEND_PORT=9
                DEV_MODE=""
                LT_PATH=turn LT_CONCURRENCY=1 LT_TURNS=3 LT_TTFT_MS=100 LT_TOKENS_PER_SECOND=50 LT_RESPONSE_TOKENS=40
                LT_MOCK_FLAGS_SET=()
                LT_CLEAN=false LT_COMPRESS=false LT_TOOL_AGENT=false
                LT_PROVIDER=jf1450-cli LT_MODEL=m LT_REAL=true LT_MESSAGE="" LT_PROMPTS_FILE="" LT_PROMPTS_JSON=""
                """.formatted(home));
        for (var name : FUNCTIONS) {
            var m = Pattern.compile("(?ms)^" + Pattern.quote(name) + "\\(\\) \\{\\n.*?^\\}\\n").matcher(script);
            assertTrue(m.find(), "jclaw.sh no longer defines " + name);
            harness.append(m.group());
        }
        harness.append("do_loadtest\n");
        var pb = new ProcessBuilder("/bin/bash", "-c", harness.toString(), "jclaw.sh").redirectErrorStream(true);
        var env = pb.environment();
        env.put("PATH", tmp.resolve("bin") + File.pathSeparator + System.getenv("PATH"));
        env.put("PLAY_SECRET", "jf1450-secret");
        env.put("STUB_REPORT", tmp.resolve("report.json").toString());
        var p = pb.start();
        var out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(p.waitFor(60, TimeUnit.SECONDS), "the harness hung");
        var lines = out.lines().toList();
        // The report's JSON, pretty-printed, ends at its first line that closes the top-level object.
        int end = lines.indexOf("}");
        assertTrue(end > 0, () -> "no report was printed:\n" + out);
        return new Run(p.exitValue(), lines.subList(end + 1, lines.size()));
    }

    private static void executable(Path file, String body) throws IOException {
        Files.createDirectories(file.getParent());
        Files.writeString(file, body);
        if (!file.toFile().setExecutable(true)) throw new IOException("cannot mark " + file + " executable");
    }
}
