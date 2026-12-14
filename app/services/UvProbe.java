package services;

import java.nio.file.Path;
import java.util.function.Supplier;

/**
 * Detect whether {@code uv} (the Astral Python package/venv manager) runs.
 * jclaw's local image and video sidecars are both launched with {@code uv run
 * serve.py}, and {@code uv} bootstraps the Python interpreter and the isolated
 * venv (torch/diffusers) — so {@code uv} is the single shared prerequisite jclaw
 * needs to verify, mirroring {@link services.transcription.FfmpegProbe}'s role for
 * ffmpeg.
 *
 * <p>Probe lazily on first use and cache the result. A failure is probed again
 * after {@link ProbeCache#RETRY_FAILED_AFTER}, so installing or repairing uv needs
 * no restart. The Settings UI reads {@link #current} to surface a "uv missing"
 * banner, and the sidecar managers ({@link services.imagegen.LocalImageSidecarManager},
 * {@link services.videogen.LocalVideoSidecarManager}) read it to fail fast with a
 * clear error before attempting to spawn a daemon.
 */
public final class UvProbe {

    public record ProbeResult(boolean available, String reason) {}

    private static final ProbeCache<ProbeResult> CACHE =
            new ProbeCache<>(new ProbeResult(false, "uv probe has not run yet"));

    /** Bound only by {@link #callWithStandInForTest}: the program a probe runs in place of {@code uv} on PATH. */
    private static final ScopedValue<Path> STAND_IN_FOR_TEST = ScopedValue.newInstance();

    private UvProbe() {}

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
        return CACHE.currentOrProbe(UvProbe::run, ProbeResult::available);
    }

    public static boolean isAvailable() {
        return current().available();
    }

    public static void setForTest(ProbeResult forced) {
        CACHE.setForTest(forced);
    }

    /**
     * Test seam (JF-1053): while {@code body} runs on this thread, a probe runs {@code uv} in place of the {@code uv} on
     * PATH, so a test has uv break and come back. {@code CapabilityRulesTest} fails the build if anything in
     * {@code app/} calls it.
     */
    public static <T> T callWithStandInForTest(Path uv, Supplier<T> body) {
        return ScopedValue.where(STAND_IN_FOR_TEST, uv).call(body::get);
    }

    private static ProbeResult run() {
        var program = STAND_IN_FOR_TEST.isBound() ? STAND_IN_FOR_TEST.get().toString() : "uv";
        var r = ExecutableProbeSupport.probeOnPath(program, "uv", "--version", "UvProbe",
                " — install uv to enable the local sidecars");
        return new ProbeResult(r.available(), r.reason());
    }
}
