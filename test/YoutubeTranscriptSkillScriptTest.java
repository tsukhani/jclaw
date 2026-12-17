import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.concurrent.TimeUnit;

/**
 * Runs the fetch script the bundled youtube-transcript skill tells the agent to pass to {@code exec}, as written in
 * its SKILL.md, through {@code /bin/sh} as {@code exec} does. A transcript over 4,000 characters must land in its file
 * with only a summary line printed, so it never passes through the model's context (JF-1219). The YouTube library is
 * replaced by a stub module on {@code PYTHONPATH}, which stands in for its network call.
 */
class YoutubeTranscriptSkillScriptTest extends UnitTest {

    private static final String VIDEO_ID = "abc123def45";

    private Path dir;

    @BeforeEach
    void stubTheLibrary() throws Exception {
        var probe = new ProcessBuilder("python3", "-c", "pass").redirectErrorStream(true).start();
        Assumptions.assumeTrue(probe.waitFor(30, TimeUnit.SECONDS) && probe.exitValue() == 0,
                "python3 is not on this host");
        dir = Files.createTempDirectory("yt-skill-");
        var pkg = Files.createDirectories(dir.resolve("stub/youtube_transcript_api"));
        Files.writeString(pkg.resolve("__init__.py"), """
                import json, os
                class _Snippet:
                    def __init__(self, start, text):
                        self.start, self.text = start, text
                class YouTubeTranscriptApi:
                    def fetch(self, video_id):
                        with open(os.environ["STUB_SEEN"], "w") as f:
                            f.write(video_id)
                        with open(os.environ["STUB_CAPTIONS"]) as f:
                            return [_Snippet(c["start"], c["text"]) for c in json.load(f)]
                """);
        Files.createDirectories(dir.resolve("work"));
    }

    @AfterEach
    void removeTheFiles() throws IOException {
        if (dir == null) return;
        try (var paths = Files.walk(dir)) {
            for (var p : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(p);
        }
    }

    @Test
    void aTranscriptOverFourThousandCharactersGoesToItsFileAndOnlyItsSummaryIsPrinted() throws Exception {
        var line = "[00:00] " + "x".repeat(3993);

        var out = runSkillScript("[{\"start\": 0.0, \"text\": \"" + "x".repeat(3993) + "\"}]");

        assertEquals("SAVED:youtube-transcript/" + VIDEO_ID + "-transcript.txt LINES:1 CHARS:4001\n", out);
        assertEquals(line + "\n", Files.readString(
                dir.resolve("work/youtube-transcript/" + VIDEO_ID + "-transcript.txt"), StandardCharsets.UTF_8));
    }

    @Test
    void aTranscriptOfFourThousandCharactersIsPrintedAndNoFileIsWritten() throws Exception {
        var line = "[00:00] " + "x".repeat(3992);

        var out = runSkillScript("[{\"start\": 0.0, \"text\": \"" + "x".repeat(3992) + "\"}]");

        assertEquals("TOTAL:1\n" + line + "\n", out);
        assertFalse(Files.exists(dir.resolve("work/youtube-transcript")));
    }

    @Test
    void eachCaptionBecomesOneDecodedTimestampedLineForTheVideoAsked() throws Exception {
        var out = runSkillScript("""
                [{"start": 0.08, "text": "When I talk"},
                 {"start": 72.5, "text": "a &amp; b\\nc"},
                 {"start": 3725.9, "text": "  spaced   out "}]""");

        assertEquals("TOTAL:3\n[00:00] When I talk\n[01:12] a & b c\n[62:05] spaced out\n", out);
        assertEquals(VIDEO_ID, Files.readString(dir.resolve("seen.txt")));
    }

    private String runSkillScript(String captionsJson) throws Exception {
        Files.writeString(dir.resolve("captions.json"), captionsJson);
        var pb = new ProcessBuilder("/bin/sh", "-c", skillScript().replace("'VIDEO_ID'", "'" + VIDEO_ID + "'"))
                .directory(dir.resolve("work").toFile())
                .redirectOutput(dir.resolve("stdout.txt").toFile())
                .redirectError(dir.resolve("stderr.txt").toFile());
        pb.environment().put("PYTHONPATH", dir.resolve("stub").toString());
        pb.environment().put("STUB_CAPTIONS", dir.resolve("captions.json").toString());
        pb.environment().put("STUB_SEEN", dir.resolve("seen.txt").toString());
        var p = pb.start();
        assertTrue(p.waitFor(60, TimeUnit.SECONDS), "the skill's script finished");
        assertEquals(0, p.exitValue(), Files.readString(dir.resolve("stderr.txt")));
        return Files.readString(dir.resolve("stdout.txt"), StandardCharsets.UTF_8);
    }

    /** The command block in SKILL.md's fetch step, from its {@code python3 -} line to the heredoc's closing line. */
    private static String skillScript() throws IOException {
        var lines = Files.readAllLines(Path.of("skills/youtube-transcript/SKILL.md"));
        int start = -1;
        for (int i = 0; i < lines.size() && start < 0; i++) {
            if (lines.get(i).strip().startsWith("python3 - 'VIDEO_ID' <<'PY'")) start = i;
        }
        assertTrue(start >= 0, "SKILL.md holds the fetch command");
        int indent = lines.get(start).indexOf("python3");
        var script = new ArrayList<String>();
        for (int i = start; i < lines.size(); i++) {
            var l = lines.get(i);
            script.add(l.length() >= indent ? l.substring(indent) : l.strip());
            if (i > start && l.strip().equals("PY")) return String.join("\n", script) + "\n";
        }
        throw new AssertionError("the fetch command's heredoc is closed by a PY line: " + script);
    }
}
