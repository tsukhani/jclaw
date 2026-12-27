import agents.ToolContext;
import models.Agent;
import models.Message;
import models.MessageAttachment;
import models.MessageRole;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.Play;
import play.test.UnitTest;
import services.AgentService;
import services.AtomicDirSwap;
import services.ConfigService;
import services.ConversationService;
import services.Tx;
import services.transcription.FfmpegProbe;
import services.transcription.FfmpegProcess;
import services.transcription.LlmAudio;
import services.tts.VoiceNoteEncoder;
import services.video.FrameSampler;
import tools.DiarizeAudioTool;
import tools.HarnessSandbox;
import utils.SandboxHiddenRoots;
import utils.TestJvm;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * JF-738: every ffmpeg and ffprobe run reads media a sender on any channel supplies, so none may start with JClaw's
 * secrets in its environment. Each launch site runs a stand-in that records the environment it was given, started
 * while JClaw's own environment holds {@code PLAY_SECRET} and {@code JCLAW_ADMIN_PASSWORD}.
 */
class FfmpegProcessEnvTest extends UnitTest {

    private static final Map<String, String> HOST_VARIABLES = Map.of(
            "PLAY_SECRET", "jf738-play-secret",
            "JCLAW_ADMIN_PASSWORD", "jf738-admin-password",
            "JF738_PLAIN", "kept");
    private static final String RUN_MARK = "--- jf738 run";
    private static final Pattern ENV_LINE = Pattern.compile("^([A-Za-z_][A-Za-z0-9_]*)=(.*)$");
    private static final long TRANSCODE_THRESHOLD_BYTES = 6L * 1024 * 1024;

    private final ScrapeConfigGuard config = new ScrapeConfigGuard();
    private Path dir;

    @BeforeEach
    void makeStandInFolder() throws IOException {
        ShellSandboxDefaults.reset();
        dir = Files.createTempDirectory("jf738-ffmpeg-");
    }

    @AfterEach
    void removeStandInFolder() throws IOException {
        config.restore();
        ShellSandboxDefaults.reset();
        try (var paths = Files.walk(dir)) {
            for (var p : paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
        }
    }

    // --- LlmAudio: an audio attachment transcoded for the model ---

    @Test
    void anAudioAttachmentOverTheThresholdIsTranscodedByAnFfmpegGivenNoSecrets() throws Exception {
        var ffmpeg = standIn("ffmpeg", "for a in \"$@\"; do out=$a; done\nprintf transcoded > \"$out\"");
        var source = audioOfSize("voice.wav", TRANSCODE_THRESHOLD_BYTES + 1);

        var prepared = FfmpegProcess.callWithStandInsForTest(Map.of("ffmpeg", ffmpeg), HOST_VARIABLES,
                () -> LlmAudio.prepare(source, "audio/wav"));

        assertEquals(new LlmAudio.Prepared(base64("transcoded"), "mp3"), prepared);
        assertRunsGotNoSecrets(runs("ffmpeg"), 1);
    }

    @Test
    void anAudioAttachmentAtTheThresholdReachesTheModelWithoutAnFfmpegRun() throws Exception {
        var ffmpeg = standIn("ffmpeg", "exit 0");
        var source = audioOfSize("voice.wav", TRANSCODE_THRESHOLD_BYTES);

        var prepared = FfmpegProcess.callWithStandInsForTest(Map.of("ffmpeg", ffmpeg), HOST_VARIABLES,
                () -> LlmAudio.prepare(source, "audio/wav"));

        assertEquals(new LlmAudio.Prepared(Base64.getEncoder().encodeToString(Files.readAllBytes(source)), "wav"),
                prepared);
        assertEquals(List.of(), runs("ffmpeg"));
    }

    @Test
    void aTranscodeTheShellSandboxConfinesIsGivenNoSecretsEither() throws Exception {
        var availability = HarnessSandbox.availability();
        assumeTrue(availability.available(), "no working sandbox here: " + availability.reason());
        // A file of the test's own in a folder every sandbox hides, so the case runs wherever the suite does, a host
        // with no certs/.env included.
        var hiddenRoot = Play.applicationPath.toPath().resolve("logs");
        assertTrue(SandboxHiddenRoots.current().contains(SandboxHiddenRoots.canonical(hiddenRoot)),
                hiddenRoot + " is one of the folders a sandbox hides");
        Files.createDirectories(hiddenRoot);
        var hidden = hiddenRoot.resolve("jf738-hidden-" + TestJvm.number() + "-" + System.nanoTime());
        Files.writeString(hidden, "jf738");
        try {
            var verdict = dir.resolve("hidden-read");
            var ffmpeg = standIn("ffmpeg", "if cat '" + hidden + "' > /dev/null 2>&1; then printf readable > '"
                    + verdict + "'; else printf hidden > '" + verdict + "'; fi\nfor a in \"$@\"; do out=$a; done\n"
                    + "printf transcoded > \"$out\"");

            var unconfined = FfmpegProcess.callWithStandInsForTest(Map.of("ffmpeg", ffmpeg), HOST_VARIABLES,
                    () -> LlmAudio.prepare(audioOfSize("unconfined.wav", TRANSCODE_THRESHOLD_BYTES + 1), "audio/wav"));
            assertEquals(new LlmAudio.Prepared(base64("transcoded"), "mp3"), unconfined);
            assertEquals("readable", Files.readString(verdict), "what the unconfined control read of the file");

            ConfigService.set(HarnessSandbox.SHELL_SANDBOX_KEY, "true");
            var confined = FfmpegProcess.callWithStandInsForTest(Map.of("ffmpeg", ffmpeg), HOST_VARIABLES,
                    () -> LlmAudio.prepare(audioOfSize("confined.wav", TRANSCODE_THRESHOLD_BYTES + 1), "audio/wav"));

            assertEquals(new LlmAudio.Prepared(base64("transcoded"), "mp3"), confined);
            assertEquals("hidden", Files.readString(verdict), "what the confined run read of the file");
            assertRunsGotNoSecrets(runs("ffmpeg"), 2);
        } finally {
            Files.deleteIfExists(hidden);
        }
    }

    // --- DiarizeAudioTool: a voice enrollment ---

    @Test
    void enrollingAVoiceSavesTheSampleAnFfmpegGivenNoSecretsExtracted() throws Exception {
        var ffmpeg = standIn("ffmpeg", "for a in \"$@\"; do out=$a; done\nprintf voice-sample > \"$out\"");
        var speaker = "Jf738 Probe " + System.nanoTime();
        var sample = DiarizeAudioTool.voiceRefsDir().resolve(speaker + ".mp3");
        var seeded = seedAudioConversation();
        try {
            var result = enrollVoice(seeded, speaker, ffmpeg);

            assertEquals("Enrolled " + speaker + "'s voice (first 8 seconds of the recording). Future diarized "
                    + "transcripts will label this voice by name. Note: the sample is sent to the configured cloud "
                    + "model with each diarization.", result);
            assertArrayEquals("voice-sample".getBytes(StandardCharsets.UTF_8), Files.readAllBytes(sample));
            assertRunsGotNoSecrets(runs("ffmpeg"), 1);
        } finally {
            Files.deleteIfExists(sample);
            Tx.run(() -> AgentService.delete(Agent.findById(seeded.agentId())));
        }
    }

    @Test
    void anEnrollmentWhoseFfmpegFailsSavesNoSampleAndItsRunGotNoSecrets() throws Exception {
        var ffmpeg = standIn("ffmpeg", "printf refused\nexit 1");
        var speaker = "Jf738 Probe " + System.nanoTime();
        var seeded = seedAudioConversation();
        try {
            var result = enrollVoice(seeded, speaker, ffmpeg);

            assertEquals("Error: could not extract a voice sample (refused).", result);
            assertFalse(Files.exists(DiarizeAudioTool.voiceRefsDir().resolve(speaker + ".mp3")));
            assertRunsGotNoSecrets(runs("ffmpeg"), 1);
        } finally {
            Tx.run(() -> AgentService.delete(Agent.findById(seeded.agentId())));
        }
    }

    private String enrollVoice(Seeded seeded, String speaker, Path ffmpeg) throws Exception {
        config.set(DiarizeAudioTool.PROVIDER_KEY, "jf738-provider");
        config.set(DiarizeAudioTool.MODEL_KEY, "jf738-model");
        config.set("provider.jf738-provider.baseUrl", "http://127.0.0.1:1");
        return FfmpegProcess.callWithStandInsForTest(Map.of("ffmpeg", ffmpeg), HOST_VARIABLES,
                () -> ToolContext.withConversation(seeded.conversationId(), () -> new DiarizeAudioTool().execute(
                        "{\"action\":\"enroll_voice\",\"speaker_name\":\"" + speaker + "\"}", null)));
    }

    // --- VoiceNoteEncoder: a spoken reply ---

    @Test
    void encodingASpokenReplyRunsAnFfmpegGivenNoSecrets() throws Exception {
        var ffmpeg = standIn("ffmpeg", "for a in \"$@\"; do out=$a; done\nprintf encoded > \"$out\"");
        var previous = FfmpegProbe.lastResult();
        FfmpegProbe.setForTest(new FfmpegProbe.ProbeResult(true, "available"));
        try {
            var encoded = FfmpegProcess.callWithStandInsForTest(Map.of("ffmpeg", ffmpeg), HOST_VARIABLES,
                    () -> VoiceNoteEncoder.forChannel(new byte[] {1, 2, 3, 4}, "telegram"));

            assertArrayEquals("encoded".getBytes(StandardCharsets.UTF_8), encoded.bytes());
            assertEquals("audio/ogg", encoded.mimeType());
            assertEquals("ogg", encoded.extension());
            assertRunsGotNoSecrets(runs("ffmpeg"), 1);
        } finally {
            FfmpegProbe.setForTest(previous);
        }
    }

    // --- FrameSampler: a video's duration and frames ---

    @Test
    void probingAVideosDurationRunsAnFfprobeGivenNoSecrets() throws Exception {
        var result = sampleTwentySecondVideo();

        assertEquals(20.0, result.durationSeconds());
        assertRunsGotNoSecrets(runs("ffprobe"), 1);
    }

    @Test
    void extractingAVideosFramesRunsAnFfmpegGivenNoSecrets() throws Exception {
        var result = sampleTwentySecondVideo();

        assertEquals(List.of(5.0, 15.0), result.frames().stream().map(FrameSampler.Frame::timestampSeconds).toList());
        for (var frame : result.frames()) {
            assertArrayEquals("jpeg".getBytes(StandardCharsets.UTF_8), frame.jpeg());
        }
        assertRunsGotNoSecrets(runs("ffmpeg"), 2);
    }

    private FrameSampler.SampleResult sampleTwentySecondVideo() throws Exception {
        var ffprobe = standIn("ffprobe", "printf 20.0");
        var ffmpeg = standIn("ffmpeg", "printf jpeg");
        var relative = "jf738-video-" + System.nanoTime() + "/clip.mp4";
        var video = AgentService.workspaceRoot().resolve(relative);
        Files.createDirectories(video.getParent());
        Files.write(video, new byte[] {0, 0, 0, 0});
        var attachment = new MessageAttachment();
        attachment.storagePath = relative;
        var previous = FfmpegProbe.lastResult();
        FfmpegProbe.setForTest(new FfmpegProbe.ProbeResult(true, "available"));
        // Pinned so 20 s comes to exactly two frames, whatever an earlier class left in this JVM's config.
        config.set("video.secondsPerFrame", "10");
        config.set("video.sampleFrames", "8");
        try {
            return FfmpegProcess.callWithStandInsForTest(Map.of("ffprobe", ffprobe, "ffmpeg", ffmpeg),
                    HOST_VARIABLES, () -> FrameSampler.sample(attachment));
        } finally {
            FfmpegProbe.setForTest(previous);
            AtomicDirSwap.deleteRecursive(video.getParent());
        }
    }

    // --- helpers ---

    private record Seeded(long agentId, long conversationId) {}

    private static Seeded seedAudioConversation() throws IOException {
        var name = "jf738-diarize-" + System.nanoTime();
        var uuid = UUID.randomUUID().toString();
        var seeded = Tx.run(() -> {
            var agent = AgentService.create(name, "openrouter", "jf738-model");
            var conversation = ConversationService.create(agent, "web", "jf738");
            var message = new Message();
            message.conversation = conversation;
            message.role = MessageRole.USER.value;
            message.content = "who is speaking?";
            message.save();
            var att = new MessageAttachment();
            att.message = message;
            att.uuid = uuid;
            att.originalFilename = "voice.wav";
            att.storagePath = name + "/attachments/" + conversation.id + "/" + uuid + ".wav";
            att.mimeType = "audio/wav";
            att.sizeBytes = 4;
            att.kind = MessageAttachment.KIND_AUDIO;
            att.save();
            return new Seeded(agent.id, conversation.id);
        });
        var file = AgentService.workspaceRoot().resolve(name + "/attachments/" + seeded.conversationId() + "/" + uuid + ".wav");
        Files.createDirectories(file.getParent());
        Files.write(file, new byte[] {1, 2, 3, 4});
        return seeded;
    }

    /**
     * A recording in a folder of its own: a sandboxed transcode gets the source's folder read-only, and on Linux that
     * mount would cover the stand-ins' dumps were the source in {@link #dir}.
     */
    private Path audioOfSize(String name, long bytes) throws IOException {
        var source = Files.createDirectories(dir.resolve("source")).resolve(name);
        try (var out = Files.newOutputStream(source)) {
            out.write(new byte[Math.toIntExact(bytes)]);
        }
        return source;
    }

    /** A program that appends the environment it was started with to its dump, then runs {@code body}. */
    private Path standIn(String name, String body) throws IOException {
        var script = dir.resolve(name);
        Files.writeString(script, "#!/bin/sh\n{ echo '" + RUN_MARK + "'; /usr/bin/env; } >> '" + dump(name) + "'\n"
                + body + "\n");
        Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwx------"));
        return script;
    }

    private Path dump(String name) {
        return dir.resolve(name + ".env");
    }

    /** The environment of each run of {@code name}'s stand-in, in order. */
    private List<Map<String, String>> runs(String name) throws IOException {
        var runs = new ArrayList<Map<String, String>>();
        if (!Files.exists(dump(name))) return runs;
        Map<String, String> current = null;
        for (var line : Files.readAllLines(dump(name))) {
            if (line.equals(RUN_MARK)) {
                current = new LinkedHashMap<>();
                runs.add(current);
                continue;
            }
            var m = ENV_LINE.matcher(line);
            if (current != null && m.matches()) current.put(m.group(1), m.group(2));
        }
        return runs;
    }

    private static void assertRunsGotNoSecrets(List<Map<String, String>> runs, int expected) {
        assertEquals(expected, runs.size(), "stand-in runs");
        for (var env : runs) {
            var seen = HOST_VARIABLES.keySet().stream().filter(env::containsKey)
                    .collect(Collectors.toUnmodifiableMap(Function.identity(), env::get));
            assertEquals(Map.of("JF738_PLAIN", "kept"), seen, "JClaw's variables a run was given");
            assertEquals(System.getenv("PATH"), env.get("PATH"), "a run keeps JClaw's PATH");
        }
    }

    private static String base64(String text) {
        return Base64.getEncoder().encodeToString(text.getBytes(StandardCharsets.UTF_8));
    }
}
