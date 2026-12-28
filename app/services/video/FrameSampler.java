package services.video;

import models.MessageAttachment;
import org.jspecify.annotations.Nullable;
import play.Logger;
import services.AgentService;
import services.AtomicDirSwap;
import services.AttachmentService;
import services.ConfigService;
import services.transcription.FfmpegProbe;
import services.transcription.FfmpegProcess;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.stream.IntStream;

/**
 * Sample evenly-spaced JPEG frames from a video attachment for the JCLAW-208
 * video-understanding pipeline. Shells out to {@code ffmpeg} (frame extraction)
 * and {@code ffprobe} (duration) with this
 * process hygiene: stderr captured to a temp file, stdout drained <em>before</em>
 * {@code waitFor} so a full pipe can't deadlock the child, a bounded timeout, and
 * {@code destroyForcibly} on a hang.
 *
 * <p>The frames feed two interpretation strategies (JCLAW-221/222): the
 * multi-image strategy threads them in as individual {@code image_url}
 * parts for a vision model, and the text-summary strategy captions each frame and
 * assembles a {@code [hh:mm:ss]} timeline for a text-only model.
 *
 * <p>The frame <em>count</em> is duration-aware (see {@link #frameCountFor}) so a
 * 12-second clip isn't oversampled to the same N as a 10-minute one. No ffmpeg on
 * PATH ⇒ {@link FrameSamplingException}; the orchestrator above catches it and
 * degrades gracefully (the video simply carries no visual summary), mirroring how
 * a missing whisper model leaves a NULL transcript.
 *
 * <p>Chat sends a conversation's videos again on every turn, so a sample is kept beside the video
 * (JF-1041), in {@link #framesFolder}: {@code duration} from a real ffprobe result only, and
 * {@code <n>/<i>.jpg} for each frame count sampled. A later sample reads them and runs neither
 * program. A set appears whole, renamed into place from a finished temporary folder, and a sample
 * whose duration was guessed or whose ffmpeg failed keeps nothing.
 */
public final class FrameSampler {

    private FrameSampler() {}

    /** One sampled frame: the JPEG bytes and the source timestamp it was taken at. */
    public record Frame(byte[] jpeg, double timestampSeconds) {}

    /**
     * The sampled frames plus the source duration. Both frame strategies need
     * the duration (multi-image header text, text-summary
     * {@code [hh:mm:ss]} lines), so it travels with the frames from the single ffprobe pass.
     */
    public record SampleResult(List<Frame> frames, double durationSeconds) {}

    public static class FrameSamplingException extends RuntimeException {
        public FrameSamplingException(String message) { super(message); }
        public FrameSamplingException(String message, Throwable cause) { super(message, cause); }
    }

    // --- duration-aware frame count (JCLAW-219 / JCLAW-208) ---

    /** Density: one sampled frame per this many seconds of video. Config key; clamped to [1,60]. */
    static final String CFG_SECONDS_PER_FRAME = "video.secondsPerFrame";
    static final int DEFAULT_SECONDS_PER_FRAME = 10;
    static final int SECONDS_PER_FRAME_MIN = 1;
    static final int SECONDS_PER_FRAME_MAX = 60;

    /** Hard ceiling on sampled frames regardless of duration. Config key; clamped to [2,32]. */
    static final String CFG_SAMPLE_FRAMES = "video.sampleFrames";
    static final int DEFAULT_SAMPLE_FRAMES = 8;
    static final int SAMPLE_FRAMES_MIN = 2;
    static final int SAMPLE_FRAMES_MAX = 32;

    /** Floor: even a 1-second clip yields at least this many frames (a start and an end). */
    static final int MIN_FRAMES = 2;

    /** Duration ffprobe falls back to when it can't read the container's metadata. */
    static final double FALLBACK_DURATION_SECONDS = 60.0;

    private static final String DURATION_FILE = "duration";
    private static final String PARTIAL_PREFIX = ".partial-";
    // The agent can write the kept files, and each is read whole: a larger one is not a kept sample.
    private static final long MAX_KEPT_DURATION_BYTES = 64;
    private static final long MAX_KEPT_FRAME_BYTES = 32L * 1024 * 1024;

    private static final int FFMPEG_FRAME_TIMEOUT_SECONDS = 30;
    private static final Duration FFPROBE_TIMEOUT = Duration.ofSeconds(15);
    // mjpeg -q:v runs 2 (best) .. 31 (worst); 3 ≈ JPEG quality ~90.
    private static final String JPEG_QSCALE = "3";

    /**
     * Target frame count for a clip of the given duration:
     * {@code clamp(round(durationSeconds / secondsPerFrame), MIN_FRAMES, sampleFramesCeiling)}.
     * A 12 s clip at the default 10 s/frame rounds to 1 → floored to {@value #MIN_FRAMES};
     * a 10-minute clip rounds to 60 → capped at the (default 8) ceiling. A non-positive
     * duration (ffprobe gave nothing useful) collapses to the floor.
     */
    public static int frameCountFor(double durationSeconds) {
        if (durationSeconds <= 0) return MIN_FRAMES;
        long raw = Math.round(durationSeconds / secondsPerFrame());
        return Math.clamp(raw, MIN_FRAMES, sampleFramesCeiling());
    }

    static int secondsPerFrame() {
        return Math.clamp(
                ConfigService.getInt(CFG_SECONDS_PER_FRAME, DEFAULT_SECONDS_PER_FRAME),
                SECONDS_PER_FRAME_MIN, SECONDS_PER_FRAME_MAX);
    }

    static int sampleFramesCeiling() {
        return Math.clamp(
                ConfigService.getInt(CFG_SAMPLE_FRAMES, DEFAULT_SAMPLE_FRAMES),
                SAMPLE_FRAMES_MIN, SAMPLE_FRAMES_MAX);
    }

    // --- sampling ---

    /**
     * Probe the attachment's duration, compute the duration-aware frame count, and
     * extract that many evenly-spaced frames. The high-level entry point the video
     * dispatcher (JCLAW-224) calls; resolves the on-disk path the same way the
     * transcription pipeline does ({@link AttachmentService#resolveOnDisk}).
     */
    public static SampleResult sample(MessageAttachment video) {
        return sample(video, Integer.MAX_VALUE);
    }

    /**
     * As {@link #sample(MessageAttachment)} but capping the frame count at
     * {@code maxFrames}. The text-summary strategy (JCLAW-222) caps below the duration-aware
     * count so its per-frame caption calls (each a full LLM round-trip) stay bounded even when an
     * operator raises {@code video.sampleFrames} to densify the native-video / multi-image
     * strategies.
     */
    public static SampleResult sample(MessageAttachment video, int maxFrames) {
        if (video == null) throw new FrameSamplingException("attachment is null");
        requireFfmpeg();
        var path = AttachmentService.resolveOnDisk(video);
        if (!Files.isReadable(path)) {
            throw new FrameSamplingException("video file is not readable: " + path);
        }
        var kept = keptFolder(path);
        var keptDuration = kept == null ? null : keptDuration(kept);
        var known = keptDuration != null ? keptDuration : probeDurationSeconds(path);
        double duration = known != null ? known : FALLBACK_DURATION_SECONDS;
        int n = Math.clamp(frameCountFor(duration), MIN_FRAMES, maxFrames);
        if (kept == null || known == null || !isKeepable(duration)) {
            return new SampleResult(sampleFrames(path, duration, n), duration);
        }
        var keptFrames = keptFrames(kept, duration, n);
        if (keptFrames != null) return new SampleResult(keptFrames, duration);
        var frames = sampleFrames(path, duration, n);
        keep(path, kept, keptDuration == null ? duration : null, n, frames);
        return new SampleResult(frames, duration);
    }

    /**
     * The folder beside {@code video} its sampled frames are kept in. Public because anything freeing an attachment's
     * bytes must delete it too.
     */
    public static Path framesFolder(Path video) {
        return video.resolveSibling(video.getFileName() + ".frames");
    }

    /**
     * Extract {@code frameCount} JPEG frames at timestamps centered in evenly-sized
     * windows across {@code [0, duration)} — i.e. {@code t_i = duration*(i+0.5)/N}.
     * Centering skips the leading title card and trailing credits/black that bookend
     * many clips, sampling a representative mid-window frame from each segment instead.
     */
    static List<Frame> sampleFrames(Path videoFile, double duration, int frameCount) {
        var frames = new ArrayList<Frame>(frameCount);
        IntStream.range(0, frameCount).forEach(i -> {
            double ts = timestamp(duration, i, frameCount);
            frames.add(new Frame(extractFrame(videoFile, ts), ts));
        });
        return frames;
    }

    private static double timestamp(double duration, int i, int frameCount) {
        return duration * (i + 0.5) / frameCount;
    }

    private static boolean isKeepable(double duration) {
        return duration > 0 && Double.isFinite(duration);
    }

    /**
     * {@code video}'s {@link #framesFolder}, canonical; null when a link puts it outside the video's own folder, since
     * the agent can write there.
     */
    private static @Nullable Path keptFolder(Path video) {
        var folder = video.getParent();
        if (folder == null) return null;
        try {
            return AgentService.acquireContained(folder, framesFolder(video).getFileName().toString());
        } catch (SecurityException _) {
            return null;
        }
    }

    private static @Nullable Double keptDuration(Path kept) {
        try {
            var file = AgentService.acquireContained(kept, DURATION_FILE);
            if (!Files.isRegularFile(file) || Files.size(file) > MAX_KEPT_DURATION_BYTES) return null;
            var duration = Double.parseDouble(Files.readString(file).trim());
            return isKeepable(duration) ? duration : null;
        } catch (IOException | SecurityException | NumberFormatException _) {
            return null;
        }
    }

    /** The {@code n} frames kept for this count, at the timestamps a sample takes them at; null unless all are there. */
    private static @Nullable List<Frame> keptFrames(Path kept, double duration, int n) {
        var frames = new ArrayList<Frame>(n);
        try {
            for (int i = 0; i < n; i++) {
                var file = AgentService.acquireContained(kept, n + "/" + i + ".jpg");
                if (!Files.isRegularFile(file) || Files.size(file) > MAX_KEPT_FRAME_BYTES) return null;
                var jpeg = Files.readAllBytes(file);
                if (jpeg.length == 0) return null;
                frames.add(new Frame(jpeg, timestamp(duration, i, n)));
            }
        } catch (IOException | SecurityException _) {
            return null;
        }
        return frames;
    }

    /** Keeps {@code frames} as count {@code n}, and {@code duration} when not kept yet. Best-effort. */
    private static void keep(Path video, Path kept, @Nullable Double duration, int n, List<Frame> frames) {
        // ffmpeg ran for seconds since kept was acquired: a link put at its name since then is not written through.
        if (!kept.equals(keptFolder(video))) return;
        try {
            Files.createDirectories(kept);
            if (duration != null) keepDuration(kept, duration);
            keepSet(kept, n, frames);
        } catch (IOException | UncheckedIOException e) {
            Logger.warn("FrameSampler: the frames sampled from %s were not kept: %s", kept.getFileName(), e.getMessage());
        }
    }

    private static void keepDuration(Path kept, double duration) throws IOException {
        var partial = Files.createTempFile(kept, PARTIAL_PREFIX, null);
        try {
            Files.writeString(partial, Double.toString(duration));
            Files.move(partial, kept.resolve(DURATION_FILE), StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(partial);
        }
    }

    private static void keepSet(Path kept, int n, List<Frame> frames) throws IOException {
        var partial = Files.createTempDirectory(kept, PARTIAL_PREFIX);
        var set = kept.resolve(Integer.toString(n));
        try {
            for (int i = 0; i < frames.size(); i++) Files.write(partial.resolve(i + ".jpg"), frames.get(i).jpeg());
            Files.move(partial, set, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            AtomicDirSwap.deleteRecursive(partial);
            // Another turn kept this count first: rename(2) onto its set fails with ENOTEMPTY, which the JDK
            // throws as a plain FileSystemException.
            if (!Files.isDirectory(set)) throw e;
        }
    }

    /** One fast input-seek to {@code timestampSeconds}, one frame out as JPEG bytes. */
    static byte[] extractFrame(Path videoFile, double timestampSeconds) {
        try {
            var stderrFile = Files.createTempFile("ffmpeg-frame-stderr", ".log");
            try {
                var pb = FfmpegProcess.builder(List.of(
                        "ffmpeg",
                        "-hide_banner",
                        "-loglevel", "error",
                        "-ss", formatSeconds(timestampSeconds), // fast input seek (before -i)
                        "-i", videoFile.toString(),
                        "-frames:v", "1",
                        "-q:v", JPEG_QSCALE,
                        "-f", "mjpeg",
                        "-"));
                pb.redirectError(stderrFile.toFile());
                var proc = pb.start();

                // Drain stdout fully BEFORE waitFor so a large frame can't backpressure
                // ffmpeg into hanging on a full stdout pipe.
                byte[] jpeg;
                try (InputStream stdout = proc.getInputStream()) {
                    jpeg = stdout.readAllBytes();
                }

                boolean exited = proc.waitFor(Duration.ofSeconds(FFMPEG_FRAME_TIMEOUT_SECONDS));
                if (!exited) {
                    proc.destroyForcibly();
                    throw new FrameSamplingException(
                            "ffmpeg frame extract at %.3fs did not finish within %ds"
                                    .formatted(timestampSeconds, FFMPEG_FRAME_TIMEOUT_SECONDS));
                }
                int rc = proc.exitValue();
                if (rc != 0) {
                    var stderr = Files.readString(stderrFile).trim();
                    throw new FrameSamplingException(
                            "ffmpeg exited %d extracting frame at %.3fs: %s"
                                    .formatted(rc, timestampSeconds, stderr.isEmpty() ? "(no stderr)" : stderr));
                }
                if (jpeg.length == 0) {
                    throw new FrameSamplingException(
                            "ffmpeg produced no frame at %.3fs (seek past end?)".formatted(timestampSeconds));
                }
                return jpeg;
            } finally {
                Files.deleteIfExists(stderrFile);
            }
        } catch (IOException e) {
            throw new FrameSamplingException("ffmpeg frame extraction failed", e);
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            throw new FrameSamplingException("interrupted while extracting frame");
        }
    }

    /**
     * Read the container duration in seconds via {@code ffprobe}. Null, for the caller to use
     * {@link #FALLBACK_DURATION_SECONDS}, when ffprobe is absent, errors, or emits an
     * unparseable value — the sampler still produces a (fixed-count) result rather
     * than failing the whole interpretation on a missing duration tag.
     */
    static @Nullable Double probeDurationSeconds(Path videoFile) {
        try {
            var stderrFile = Files.createTempFile("ffprobe-stderr", ".log");
            try {
                var pb = FfmpegProcess.builder(List.of(
                        "ffprobe",
                        "-v", "error",
                        "-show_entries", "format=duration",
                        "-of", "default=noprint_wrappers=1:nokey=1",
                        videoFile.toString()));
                pb.redirectError(stderrFile.toFile());
                var proc = pb.start();

                String out;
                try (InputStream stdout = proc.getInputStream()) {
                    out = new String(stdout.readAllBytes()).trim();
                }

                boolean exited = proc.waitFor(FFPROBE_TIMEOUT);
                if (!exited) {
                    proc.destroyForcibly();
                    Logger.warn("FrameSampler: ffprobe timed out; using fallback duration " + FALLBACK_DURATION_SECONDS + "s");
                    return null;
                }
                int rc = proc.exitValue();
                if (rc != 0 || out.isEmpty() || "N/A".equalsIgnoreCase(out)) {
                    Logger.warn("FrameSampler: ffprobe gave no usable duration (rc=" + rc + ", out='" + out
                            + "'); using fallback " + FALLBACK_DURATION_SECONDS + "s");
                    return null;
                }
                return Double.parseDouble(out);
            } finally {
                Files.deleteIfExists(stderrFile);
            }
        } catch (NumberFormatException _) {
            Logger.warn("FrameSampler: unparseable ffprobe duration; using fallback " + FALLBACK_DURATION_SECONDS + "s");
            return null;
        } catch (IOException e) {
            Logger.warn("FrameSampler: ffprobe invocation failed (" + e.getMessage()
                    + "); using fallback " + FALLBACK_DURATION_SECONDS + "s");
            return null;
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            return null;
        }
    }

    private static void requireFfmpeg() {
        var ffmpeg = FfmpegProbe.current();
        if (!ffmpeg.available()) {
            throw new FrameSamplingException("ffmpeg cannot run: " + ffmpeg.reason());
        }
    }

    /** ffmpeg {@code -ss} takes plain seconds with a decimal fraction; force a dot separator. */
    static String formatSeconds(double seconds) {
        return String.format(Locale.ROOT, "%.3f", seconds);
    }
}
