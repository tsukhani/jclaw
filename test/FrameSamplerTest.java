import models.Agent;
import models.Conversation;
import models.Message;
import models.MessageAttachment;
import models.MessageRole;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import play.test.Fixtures;
import services.AgentService;
import services.AtomicDirSwap;
import services.AttachmentService;
import services.ConfigService;
import services.ConversationService;
import services.transcription.FfmpegProbe;
import services.transcription.FfmpegProcess;
import services.video.FrameSampler;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * JCLAW-219: duration-aware frame-count math (deterministic, default + clamped
 * config) plus a guarded end-to-end sample of a real clip generated with ffmpeg's
 * lavfi {@code testsrc} (skipped when ffmpeg isn't on PATH). JF-1041: a sample is kept
 * beside its video and read back, shown with stand-ins that note each ffprobe and ffmpeg run.
 */
class FrameSamplerTest extends TransactionalUnitTest {

    @BeforeEach
    void setUp() {
        Fixtures.deleteDatabase();
        ConfigService.clearCache();
    }

    private final List<Path> clipFolders = new ArrayList<>();

    @AfterEach
    void tearDown() throws IOException {
        ConfigService.clearCache();
        for (var folder : clipFolders) AtomicDirSwap.deleteRecursive(folder);
    }

    // --- frameCountFor: duration-aware count with default config (10 s/frame, ceiling 8, floor 2) ---

    @Test
    void frameCountIsDurationAwareWithDefaults() {
        assertEquals(2, FrameSampler.frameCountFor(0),   "non-positive duration → floor");
        assertEquals(2, FrameSampler.frameCountFor(12),  "round(1.2)=1 → floored to 2");
        assertEquals(3, FrameSampler.frameCountFor(25),  "round(2.5)=3");
        assertEquals(5, FrameSampler.frameCountFor(45),  "round(4.5)=5");
        assertEquals(8, FrameSampler.frameCountFor(80),  "round(8.0)=8 → at ceiling");
        assertEquals(8, FrameSampler.frameCountFor(600), "round(60)=60 → capped at ceiling 8");
    }

    // --- config clamps: the operator can't drive N outside [floor, hard-max] ---

    @Test
    void sampleFramesCeilingIsClampedToBounds() {
        setConfig("video.sampleFrames", "100");                                  // above SAMPLE_FRAMES_MAX
        assertEquals(32, FrameSampler.frameCountFor(100_000), "ceiling clamps down to 32");

        setConfig("video.sampleFrames", "0");                                    // below SAMPLE_FRAMES_MIN
        assertEquals(2, FrameSampler.frameCountFor(100_000), "ceiling floored at 2");
    }

    @Test
    void secondsPerFrameIsClampedToBounds() {
        setConfig("video.secondsPerFrame", "0");                                 // below min → clamps to 1
        assertEquals(5, FrameSampler.frameCountFor(5),   "1 s/frame: 5 s → 5 frames (≤ ceiling 8)");

        setConfig("video.secondsPerFrame", "1000");                              // above max → clamps to 60
        assertEquals(2, FrameSampler.frameCountFor(120), "60 s/frame: 120 s → round(2)=2");
    }

    @Test
    void aSampleRefusedBecauseFfmpegCannotRunNamesTheFault(@TempDir Path dir) throws Exception {
        var crashing = dir.resolve("ffmpeg");
        Files.writeString(crashing, "#!/bin/sh\nexit 134\n");
        Files.setPosixFilePermissions(crashing, PosixFilePermissions.fromString("rwx------"));
        var absent = dir.resolve("absent");
        try {
            FfmpegProbe.setForTest(null);
            assertEquals("ffmpeg cannot run: ffmpeg -version exited 134", refusalWith(crashing));

            FfmpegProbe.setForTest(null);
            assertEquals("ffmpeg cannot run: ffmpeg not found on PATH (" + launchFailure(absent) + ")",
                    refusalWith(absent));
        } finally {
            FfmpegProbe.setForTest(null);
        }
    }

    /** The JDK's own text for a program that cannot start, which differs between macOS and Linux. */
    private static String launchFailure(Path program) {
        try {
            new ProcessBuilder(program.toString(), "-version").start().destroyForcibly();
            throw new AssertionError(program + " started");
        } catch (IOException e) {
            return e.getMessage();
        }
    }

    private static String refusalWith(Path ffmpeg) {
        return FfmpegProcess.callWithStandInsForTest(Map.of("ffmpeg", ffmpeg), Map.of(),
                () -> assertThrows(FrameSampler.FrameSamplingException.class,
                        () -> FrameSampler.sample(new MessageAttachment())).getMessage());
    }

    // --- a sample kept beside its video (JF-1041), with stand-ins for ffprobe and ffmpeg ---

    @Test
    void aSecondSampleOfTheSameCountRunsNoFfprobeOrFfmpegAndGivesTheSameFrames(@TempDir Path dir) throws Exception {
        var clip = new Clip(dir, "printf 20.0", FRAME_AT_SEEK);

        var first = clip.sample();
        var second = clip.sample();

        assertEquals(List.of("20.0", "5.0 frame at 5.000", "15.0 frame at 15.000"), first);
        assertEquals(first, second);
        assertEquals(List.of("ffprobe", "ffmpeg", "ffmpeg"), clip.runs());
        assertEquals(List.of("2/0.jpg", "2/1.jpg", "duration"), clip.kept());
    }

    @Test
    void aSampleOfAnotherCountReusesTheDurationAndKeepsBothCounts(@TempDir Path dir) throws Exception {
        var clip = new Clip(dir, "printf 20.0", FRAME_AT_SEEK);
        clip.sample();

        setConfig("video.secondsPerFrame", "5");
        var four = clip.sample();
        setConfig("video.secondsPerFrame", "10");
        var two = clip.sample();

        assertEquals(List.of("20.0", "2.5 frame at 2.500", "7.5 frame at 7.500", "12.5 frame at 12.500",
                "17.5 frame at 17.500"), four);
        assertEquals(List.of("20.0", "5.0 frame at 5.000", "15.0 frame at 15.000"), two);
        assertEquals(List.of("ffprobe", "ffmpeg", "ffmpeg", "ffmpeg", "ffmpeg", "ffmpeg", "ffmpeg"), clip.runs());
        assertEquals(List.of("2/0.jpg", "2/1.jpg", "4/0.jpg", "4/1.jpg", "4/2.jpg", "4/3.jpg", "duration"), clip.kept());
    }

    @Test
    void aSampleCappedBelowTheCountReadsTheSetKeptForTheCappedCount(@TempDir Path dir) throws Exception {
        var clip = new Clip(dir, "printf 20.0", FRAME_AT_SEEK);
        setConfig("video.secondsPerFrame", "5");
        var two = clip.sample(2);
        var four = clip.sample(Integer.MAX_VALUE);

        assertEquals(List.of("20.0", "5.0 frame at 5.000", "15.0 frame at 15.000"), two);
        assertEquals(List.of("20.0", "2.5 frame at 2.500", "7.5 frame at 7.500", "12.5 frame at 12.500",
                "17.5 frame at 17.500"), four);
        assertEquals(two, clip.sample(2));
        assertEquals(List.of("ffprobe", "ffmpeg", "ffmpeg", "ffmpeg", "ffmpeg", "ffmpeg", "ffmpeg"), clip.runs());
    }

    @Test
    void aSampleWhoseDurationFfprobeCouldNotReadKeepsNothing(@TempDir Path dir) throws Exception {
        var clip = new Clip(dir, "exit 1", FRAME_AT_SEEK);

        var first = clip.sample();
        var second = clip.sample();

        assertEquals("60.0", first.getFirst(), "the fallback duration");
        assertEquals(7, first.size(), "six frames of a minute, at the default 10 s a frame");
        assertEquals(first, second);
        var oneSample = new ArrayList<>(List.of("ffprobe"));
        oneSample.addAll(Collections.nCopies(6, "ffmpeg"));
        var both = new ArrayList<>(oneSample);
        both.addAll(oneSample);
        assertEquals(both, clip.runs(), "the second sample guessed again and ran ffmpeg again");
        assertFalse(Files.exists(clip.frames()), "nothing kept");
    }

    @Test
    void aSixtySecondDurationFfprobeReadIsKeptThoughItEqualsTheFallback(@TempDir Path dir) throws Exception {
        var clip = new Clip(dir, "printf 60.0", FRAME_AT_SEEK);

        var first = clip.sample();

        assertEquals(first, clip.sample());
        assertEquals(7, clip.runs().size(), "one ffprobe and six ffmpeg runs, for the first sample only");
        assertEquals("60.0", Files.readString(clip.frames().resolve("duration")));
    }

    @Test
    void aSampleWithAFailedFfmpegRunKeepsNothingAndTheNextSampleProbesAgain(@TempDir Path dir) throws Exception {
        var clip = new Clip(dir, "printf 20.0", "[ \"$5\" = 15.000 ] && exit 1\n" + FRAME_AT_SEEK);

        var refused = assertThrows(FrameSampler.FrameSamplingException.class, clip::sample);
        assertEquals("ffmpeg exited 1 extracting frame at 15.000s: (no stderr)", refused.getMessage());
        assertFalse(Files.exists(clip.frames()), "nothing kept, not even the duration");

        clip.ffmpeg(FRAME_AT_SEEK);
        assertEquals(List.of("20.0", "5.0 frame at 5.000", "15.0 frame at 15.000"), clip.sample());
        assertEquals(List.of("ffprobe", "ffmpeg", "ffmpeg", "ffprobe", "ffmpeg", "ffmpeg"), clip.runs());
        assertEquals(List.of("2/0.jpg", "2/1.jpg", "duration"), clip.kept());
    }

    @Test
    void aKeptFrameThatIsALinkIsNotReadAndTheFramesAreSampledAgain(@TempDir Path dir) throws Exception {
        var clip = new Clip(dir, "printf 20.0", FRAME_AT_SEEK);
        var secret = Files.writeString(dir.resolve("secret.txt"), "not a frame");
        Files.createDirectories(clip.frames().resolve("2"));
        Files.writeString(clip.frames().resolve("duration"), "20.0");
        Files.createSymbolicLink(clip.frames().resolve("2/0.jpg"), secret);
        Files.writeString(clip.frames().resolve("2/1.jpg"), "a kept frame");

        assertEquals(List.of("20.0", "5.0 frame at 5.000", "15.0 frame at 15.000"), clip.sample());
        assertEquals(List.of("ffmpeg", "ffmpeg"), clip.runs(), "the kept duration was read");
    }

    @Test
    void aFramesFolderThatIsALinkOutOfTheVideosFolderIsNeitherReadNorWritten(@TempDir Path dir) throws Exception {
        var clip = new Clip(dir, "printf 20.0", FRAME_AT_SEEK);
        var outside = Files.createDirectories(dir.resolve("outside/2"));
        Files.writeString(outside.resolve("0.jpg"), "planted");
        Files.writeString(outside.resolve("1.jpg"), "planted");
        Files.writeString(outside.resolveSibling("duration"), "20.0");
        Files.createSymbolicLink(clip.frames(), outside.getParent());

        assertEquals(List.of("20.0", "5.0 frame at 5.000", "15.0 frame at 15.000"), clip.sample());

        assertEquals(List.of("ffprobe", "ffmpeg", "ffmpeg"), clip.runs());
        assertEquals(List.of("2/0.jpg planted", "2/1.jpg planted", "duration 20.0"), filesUnder(outside.getParent()));
    }

    @Test
    void aFramesFolderSwappedForALinkWhileFfmpegRunsIsNotWrittenThrough(@TempDir Path dir) throws Exception {
        var outside = Files.createDirectories(dir.resolve("outside"));
        var clip = new Clip(dir, "printf 20.0", "");
        // \n, not %n (S3457): the format string is a shell script, whose lines end in LF on any platform.
        clip.ffmpeg("[ -L '%1$s' ] || { rm -rf '%1$s'; ln -s '%2$s' '%1$s'; }\n".formatted(clip.frames(), outside)
                + FRAME_AT_SEEK);

        assertEquals(List.of("20.0", "5.0 frame at 5.000", "15.0 frame at 15.000"), clip.sample());

        assertTrue(Files.isSymbolicLink(clip.frames()), "the stand-in put its link in place");
        assertEquals(List.of(), filesUnder(outside));
    }

    @Test
    void aKeptDurationOfSixtyFourBytesIsReadAndOneOfSixtyFiveIsProbedAgain(@TempDir Path dir) throws Exception {
        var clip = new Clip(dir, "printf 20.0", FRAME_AT_SEEK);
        Files.createDirectories(clip.frames().resolve("2"));
        Files.writeString(clip.frames().resolve("2/0.jpg"), "kept 0");
        Files.writeString(clip.frames().resolve("2/1.jpg"), "kept 1");
        var kept = List.of("20.0", "5.0 kept 0", "15.0 kept 1");

        Files.writeString(clip.frames().resolve("duration"), "20.0" + " ".repeat(60));
        assertEquals(kept, clip.sample());
        assertEquals(List.of(), clip.runs());

        Files.writeString(clip.frames().resolve("duration"), "20.0" + " ".repeat(61));
        assertEquals(kept, clip.sample());
        assertEquals(List.of("ffprobe"), clip.runs());
    }

    /** Each file under {@code root}, links not followed, as its relative path and its text, in order. */
    private static List<String> filesUnder(Path root) throws IOException {
        try (var files = Files.walk(root)) {
            var out = new ArrayList<String>();
            for (var f : files.filter(Files::isRegularFile).sorted().toList()) {
                out.add(root.relativize(f) + " " + Files.readString(f));
            }
            return out;
        }
    }

    /** An ffmpeg stand-in's body printing the time it seeks to as the frame: argument five follows {@code -ss}. */
    private static final String FRAME_AT_SEEK = "printf 'frame at %s' \"$5\"";

    /** A video file under the workspace, sampled with stand-ins that note each run of ffprobe and ffmpeg in order. */
    private final class Clip {
        private final Path dir;
        private final Path video;
        private final MessageAttachment attachment;

        Clip(Path dir, String ffprobeBody, String ffmpegBody) throws IOException {
            var agentName = "jf1041-frames-" + UUID.randomUUID();
            var saved = AgentService.workspaceRoot().resolve(agentName + "/clip.mp4");
            Files.createDirectories(saved.getParent());
            clipFolders.add(saved.getParent());
            Files.write(saved, new byte[] {0, 0, 0, 0});
            this(dir, saved, AttachmentFixture.unsaved(agentName, "clip.mp4"), ffprobeBody, ffmpegBody);
        }

        Clip(Path dir, Path video, MessageAttachment attachment, String ffprobeBody, String ffmpegBody) throws IOException {
            this.dir = dir;
            this.video = video;
            this.attachment = attachment;
            standIn("ffprobe", ffprobeBody);
            ffmpeg(ffmpegBody);
            setConfig("video.secondsPerFrame", "10");
            setConfig("video.sampleFrames", "8");
        }

        void ffmpeg(String body) throws IOException {
            standIn("ffmpeg", body);
        }

        private void standIn(String name, String body) throws IOException {
            var script = dir.resolve(name);
            Files.writeString(script, "#!/bin/sh\necho " + name + " >> '" + dir.resolve("runs.log") + "'\n" + body + "\n");
            Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwx------"));
        }

        List<String> sample() {
            return sample(Integer.MAX_VALUE);
        }

        /** The duration, then each frame as its timestamp and its bytes. */
        List<String> sample(int maxFrames) {
            var previous = FfmpegProbe.lastResult();
            FfmpegProbe.setForTest(new FfmpegProbe.ProbeResult(true, "available"));
            try {
                var result = FfmpegProcess.callWithStandInsForTest(
                        Map.of("ffprobe", dir.resolve("ffprobe"), "ffmpeg", dir.resolve("ffmpeg")), Map.of(),
                        () -> FrameSampler.sample(attachment, maxFrames));
                var shown = new ArrayList<String>();
                shown.add(String.valueOf(result.durationSeconds()));
                shown.addAll(result.frames().stream().map(frame -> frame.timestampSeconds() + " "
                        + new String(frame.jpeg(), StandardCharsets.UTF_8)).toList());
                return shown;
            } finally {
                FfmpegProbe.setForTest(previous);
            }
        }

        Path frames() {
            return FrameSampler.framesFolder(video);
        }

        List<String> runs() throws IOException {
            var log = dir.resolve("runs.log");
            return Files.exists(log) ? Files.readAllLines(log) : List.of();
        }

        /** Every file kept beside the video, relative to its frames folder, in order. */
        List<String> kept() throws IOException {
            try (var files = Files.walk(frames())) {
                return files.filter(Files::isRegularFile).map(f -> frames().relativize(f).toString()).sorted().toList();
            }
        }
    }

    // --- where a clip is, once its agent is renamed or a subagent's (JCLAW-1476) ---

    /** An ffmpeg stand-in's body printing the video it is given as the frame: argument seven follows {@code -i}. */
    private static final String ITS_INPUT = "cat \"$7\"";

    @Test
    void aClipSentBeforeItsAgentWasRenamedIsSampledAndItsFramesKeptWhereTheRenameMovedIt(@TempDir Path dir)
            throws Exception {
        var agent = AgentService.create("jclaw1476-clip-before", "openrouter", "gpt-4.1");
        var saved = savedClip(agent);
        AgentService.update(agent, "jclaw1476-clip-after", "openrouter", "gpt-4.1", true);
        clipFolders.add(AgentService.workspacePath("jclaw1476-clip-after"));

        assertSampledIn("jclaw1476-clip-after", saved, dir);
    }

    @Test
    void aClipOfASubagentsConversationIsSampledAndItsFramesKeptInItsRootAgentsWorkspace(@TempDir Path dir)
            throws Exception {
        var root = AgentService.create("jclaw1476-clip-root", "openrouter", "gpt-4.1");
        clipFolders.add(AgentService.workspacePath(root.name));
        var child = new Agent();
        child.name = "jclaw1476-clip-child";
        child.modelProvider = "openrouter";
        child.modelId = "gpt-4.1";
        child.parentAgent = root;
        child.save();

        assertSampledIn(root.name, savedClip(child), dir);
    }

    private static MessageAttachment savedClip(Agent agent) {
        var message = ConversationService.appendUserMessage(ConversationService.create(agent, "web", "admin"), "Watch it.");
        return AttachmentService.persistGeneratedAttachment(agent, message, "the clip".getBytes(StandardCharsets.UTF_8),
                "video/mp4", null, "clip.mp4");
    }

    private void assertSampledIn(String workspace, MessageAttachment saved, Path dir) throws IOException {
        var leaf = saved.storagePath.substring(saved.storagePath.lastIndexOf('/') + 1);
        var video = AgentService.workspacePath(workspace)
                .resolve("attachments/" + saved.message.conversation.id + "/" + leaf);
        var clip = new Clip(dir, video, saved, "printf 20.0", ITS_INPUT);

        assertEquals(List.of("20.0", "5.0 the clip", "15.0 the clip"), clip.sample());
        assertEquals(List.of("2/0.jpg", "2/1.jpg", "duration"), clip.kept());
    }

    // --- end-to-end: real ffmpeg/ffprobe over a generated clip (guarded on ffmpeg present) ---

    @Test
    void samplesRealClipIntoValidJpegFrames() throws Exception {
        assumeTrue(FfmpegProbe.isAvailable(), "ffmpeg/ffprobe not on PATH — skipping integration sample");

        var agent = new Agent();
        agent.name = "video-agent";
        agent.modelProvider = "openrouter";
        agent.modelId = "qwen/qwen2.5-vl-72b-instruct";
        agent.save();

        var conversation = new Conversation();
        conversation.agent = agent;
        conversation.channelType = "web";
        conversation.peerId = "tester";
        conversation.save();

        var message = new Message();
        message.conversation = conversation;
        message.role = MessageRole.USER.value;
        message.content = "what happens in this video?";
        message.save();

        // Generate a 40 s test pattern directly under the agent workspace so the
        // attachment's storagePath resolves exactly as the send path would write it.
        var uuid = UUID.randomUUID().toString();
        var dir = AgentService.acquireWorkspacePath(agent.name, "attachments/" + conversation.id);
        Files.createDirectories(dir);
        var videoPath = dir.resolve(uuid + ".mp4");
        generateTestVideo(videoPath, 40);

        var att = new MessageAttachment();
        att.message = message;
        att.uuid = uuid;
        att.originalFilename = "clip.mp4";
        att.storagePath = agent.name + "/attachments/" + conversation.id + "/" + uuid + ".mp4";
        att.mimeType = "video/mp4";
        att.sizeBytes = Files.size(videoPath);
        att.kind = MessageAttachment.KIND_VIDEO;
        att.save();

        try {
            var result = FrameSampler.sample(att);
            assertEquals(40.0, result.durationSeconds(), 1.0, "ffprobe reads ~40 s duration");
            var frames = result.frames();

            // 40 s at the default 10 s/frame → round(4.0) = 4 frames.
            assertEquals(4, frames.size(), "duration-aware count for a 40 s clip at default density");
            double prev = -1;
            for (var f : frames) {
                assertNotNull(f.jpeg());
                assertTrue(f.jpeg().length > 0, "frame has bytes");
                // JPEG SOI magic: FF D8 FF.
                assertEquals((byte) 0xFF, f.jpeg()[0], "JPEG byte 0");
                assertEquals((byte) 0xD8, f.jpeg()[1], "JPEG byte 1");
                assertEquals((byte) 0xFF, f.jpeg()[2], "JPEG byte 2");
                assertTrue(f.timestampSeconds() > prev, "timestamps strictly ascending");
                assertTrue(f.timestampSeconds() > 0 && f.timestampSeconds() < 40, "timestamp within clip");
                prev = f.timestampSeconds();
            }
        } finally {
            Files.deleteIfExists(videoPath);
            AtomicDirSwap.deleteRecursive(FrameSampler.framesFolder(videoPath));
        }
    }

    private void generateTestVideo(Path out, int seconds) throws Exception {
        var pb = new ProcessBuilder(
                "ffmpeg", "-hide_banner", "-loglevel", "error", "-y",
                "-f", "lavfi",
                "-i", "testsrc=duration=" + seconds + ":size=128x128:rate=5",
                "-pix_fmt", "yuv420p",
                out.toString());
        pb.redirectErrorStream(true);
        var proc = pb.start();
        try (var s = proc.getInputStream()) { s.readAllBytes(); }
        assertTrue(proc.waitFor(Duration.ofSeconds(60)), "ffmpeg testsrc generation finished");
        assertEquals(0, proc.exitValue(), "ffmpeg testsrc generation succeeded");
    }

    private void setConfig(String key, String value) {
        ConfigService.set(key, value);
        ConfigService.clearCache();
    }
}
