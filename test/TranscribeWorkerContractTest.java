import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;
import play.Play;
import play.test.UnitTest;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * What the transcription worker, {@code sidecar/asr/transcribe.py}, declares and resolves, asked of the
 * script itself under {@code python3}, as {@link ScrapeSidecarContractTest} does. Nothing here needs the
 * worker's own packages, so it runs on any host with a Python.
 */
class TranscribeWorkerContractTest extends UnitTest {

    private static final String MARKER = "PROBE:";

    /** Run {@code script} with the worker's directory as {@code sys.argv[1]} and parse the marked JSON it prints. */
    private static JsonObject probe(String script) throws Exception {
        var dir = new File(Play.applicationPath, "sidecar/asr");
        assertTrue(new File(dir, "transcribe.py").isFile(), "sidecar/asr/transcribe.py has moved or gone");
        var proc = new ProcessBuilder(List.of("python3", "-c", script, dir.getAbsolutePath()))
                .redirectErrorStream(true).start();
        assertTrue(proc.waitFor(60, TimeUnit.SECONDS), "transcribe.py probe timed out");
        var stdout = new String(proc.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
        assertEquals(0, proc.exitValue(), "transcribe.py probe failed: " + stdout);
        var answer = stdout.lines().filter(l -> l.startsWith(MARKER)).reduce((a, b) -> b);
        assertTrue(answer.isPresent(), "transcribe.py probe printed no answer: " + stdout);
        return JsonParser.parseString(answer.get().substring(MARKER.length())).getAsJsonObject();
    }

    private static List<String> strings(JsonObject out, String field) {
        var values = new ArrayList<String>();
        out.getAsJsonArray(field).forEach(e -> values.add(e.getAsString()));
        return values;
    }

    /**
     * faster-whisper 1.2.1's decode_audio passes {@code metadata_errors} to {@code av.open}, which PyAV 19.0.0
     * removed: every request failed with a TypeError on Linux, where faster-whisper decodes (JF-1506).
     */
    @Test
    void theWorkerHoldsPyAvBelowTheReleaseThatBreaksFasterWhisperDecoding() throws Exception {
        var out = probe("""
                import json, re, sys, tomllib
                text = open(sys.argv[1] + "/transcribe.py", encoding="utf-8").read()
                # The PEP 723 reference regex for a metadata block.
                m = re.search(r"(?m)^# /// script$\\s(?P<content>(^#(| .*)$\\s)+)^# ///$", text)
                toml = "".join(l[2:] if l.startswith("# ") else l[1:] for l in m.group("content").splitlines(keepends=True))
                deps = tomllib.loads(toml)["dependencies"]
                print("PROBE:" + json.dumps({"av": [d for d in deps if re.match(r"av\\b", d)]}))
                """);
        assertEquals(List.of("av<19"), strings(out, "av"));
    }
}
