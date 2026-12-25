import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;
import play.Play;
import play.test.UnitTest;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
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

    /** Where faster-whisper 1.2.1 loads each size JClaw offers ({@code faster_whisper.utils._MODELS}). */
    private static final Map<String, String> FASTER_WHISPER_REPOS = Map.of(
            "small", "Systran/faster-whisper-small",
            "medium", "Systran/faster-whisper-medium",
            "large-v3", "Systran/faster-whisper-large-v3",
            "large-v3-turbo", "mobiuslabsgmbh/faster-whisper-large-v3-turbo");

    private static Map<String, String> strings(JsonObject out) {
        var values = new TreeMap<String, String>();
        out.entrySet().forEach(e -> values.put(e.getKey(), e.getValue().getAsString()));
        return values;
    }

    /** Off Apple silicon, prefetch and status look in the repository faster-whisper loads from (JF-1507). */
    @Test
    void offAppleSiliconEachSizeReportsTheRepositoryFasterWhisperLoads() throws Exception {
        var out = probe("""
                import json, sys
                sys.path.insert(0, sys.argv[1])
                import transcribe
                transcribe.is_apple_silicon = lambda: False
                sizes = ["small", "medium", "large-v3", "large-v3-turbo"]
                print("PROBE:" + json.dumps({s: transcribe._engine_repo(s)[1] for s in sizes}))
                """);
        assertEquals(new TreeMap<>(FASTER_WHISPER_REPOS), strings(out));
    }

    /**
     * The model a transcription loads is the one prefetch fetched and status reports. faster-whisper stands
     * in as a module that records what WhisperModel was given, and has no GPU.
     */
    @Test
    void offAppleSiliconTheLoadedModelIsTheReportedOne() throws Exception {
        var out = probe("""
                import json, sys, types
                sys.path.insert(0, sys.argv[1])
                loaded = []
                class WhisperModel:
                    def __init__(self, model, device, compute_type):
                        loaded.append(model)
                        if device == "cuda":
                            raise RuntimeError("no GPU here")
                    def transcribe(self, audio, **kwargs):
                        return iter([]), None
                sys.modules["faster_whisper"] = types.SimpleNamespace(WhisperModel=WhisperModel)
                import transcribe
                transcribe.is_apple_silicon = lambda: False
                answer = {}
                for size in ["small", "medium", "large-v3", "large-v3-turbo"]:
                    transcribe.run_ct2_cached("clip.wav", size, None)
                    answer[size] = loaded[-1]
                print("PROBE:" + json.dumps(answer))
                """);
        assertEquals(new TreeMap<>(FASTER_WHISPER_REPOS), strings(out));
    }
}
