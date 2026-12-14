package services.transcription;

import services.ExecutableProbeSupport;
import services.ProbeCache;

import java.util.List;

/**
 * Detect whether {@code ffmpeg} runs. Video frame sampling and voice-note
 * encoding shell out to it.
 *
 * <p>Probe lazily on first use and cache the result. A failure is probed again
 * after {@link ProbeCache#RETRY_FAILED_AFTER}, so a repair made while JClaw runs,
 * such as a Homebrew upgrade of a library ffmpeg links against, needs no restart.
 * A success is kept: an ffmpeg that breaks later fails in the run itself. The Settings UI
 * reads {@link #current} to surface an "ffmpeg missing" banner; {@code FrameSampler}
 * and {@code VoiceNoteEncoder} read it before spawning the process.
 */
public final class FfmpegProbe {

    public record ProbeResult(boolean available, String reason) {}

    private static final ProbeCache<ProbeResult> CACHE =
            new ProbeCache<>(new ProbeResult(false, "ffmpeg probe has not run yet"));

    private FfmpegProbe() {}

    /** Run the probe, update cache, return result. */
    public static ProbeResult probe() {
        return CACHE.set(run());
    }

    /** Most recent probe result; returns the unrun sentinel until {@link #probe} has been called. */
    public static ProbeResult lastResult() {
        return CACHE.get();
    }

    /** The cached result, probed on first use and again for a failure once its retry window has passed. */
    public static ProbeResult current() {
        return CACHE.currentOrProbe(FfmpegProbe::run, ProbeResult::available);
    }

    public static boolean isAvailable() {
        return current().available();
    }

    public static void setForTest(ProbeResult forced) {
        CACHE.setForTest(forced);
    }

    private static ProbeResult run() {
        var r = ExecutableProbeSupport.probeOnPath(FfmpegProcess.builder(List.of("ffmpeg", "-version")),
                "ffmpeg", "-version", "FfmpegProbe", "");
        return new ProbeResult(r.available(), r.reason());
    }
}
