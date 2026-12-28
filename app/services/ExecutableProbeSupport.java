package services;

import org.jspecify.annotations.Nullable;
import play.Logger;
import utils.SubprocessEnv;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Shared mechanism for detecting whether a CLI binary is on PATH by running
 * {@code <binary> <versionArg>} with a bounded timeout and inspecting the exit
 * code. Mirrors {@link LocalProviderProbeSupport} (which does the equivalent for
 * the local-LLM {@code /models} probes): the per-prerequisite probe classes
 * ({@link services.transcription.FfmpegProbe}, {@link services.UvProbe})
 * keep their own typed result record and cached facade, delegating only this
 * identical detection logic here.
 */
public final class ExecutableProbeSupport {

    /**
     * {@code -version}/{@code --version} prints and exits within milliseconds;
     * bound the wait anyway so a hung binary can't stall startup forever.
     */
    private static final Duration PROBE_TIMEOUT = Duration.ofSeconds(5);

    /** @param missing whether the binary could not be started at all, rather than failing once it ran */
    public record Result(boolean available, String reason, boolean missing) {}

    /**
     * Availability classification plus the command's combined stdout/stderr, for
     * callers that need the printed output (e.g. a version line) rather than just
     * a boolean. See {@link #probeCapturing}.
     *
     * @param missing as {@link Result#missing}
     */
    public record CapturedResult(boolean available, String reason, @Nullable String output, boolean missing) {

        /** Valid only when {@link #available()} — an unavailable probe captured nothing. */
        public String resolvedOutput() {
            if (output == null) throw new IllegalStateException("probe unavailable: " + reason);
            return output;
        }
    }

    private ExecutableProbeSupport() {}

    /**
     * Like {@link #probeOnPath} but captures the command's combined stdout/stderr
     * so a caller can surface the printed version line
     * ({@link services.OcrHealthProbe}).
     *
     * @param binary       the executable to look up on PATH (e.g. {@code "tesseract"})
     * @param versionArg   the version flag (e.g. {@code "--version"})
     * @param notFoundHint trailing hint appended to the "not found on PATH" reason
     */
    public static CapturedResult probeCapturing(String binary, String versionArg, String notFoundHint) {
        return probeCapturing(List.of(binary, versionArg), notFoundHint);
    }

    /**
     * {@link #probeCapturing(String, String, String)} for a command line of any length, with the same
     * timeout and classification; the reasons name the whole command line.
     *
     * @param argv         the command, its executable first, looked up on PATH
     * @param notFoundHint trailing hint appended to the "not found on PATH" reason
     */
    public static CapturedResult probeCapturing(List<String> argv, String notFoundHint) {
        var binary = argv.getFirst();
        var pb = new ProcessBuilder(argv);
        SubprocessEnv.apply(pb);
        pb.redirectErrorStream(true);
        try {
            return outcomeOf(pb.start(), binary, String.join(" ", argv), "ExecutableProbeSupport", PROBE_TIMEOUT);
        } catch (IOException e) {
            return new CapturedResult(false, notFound(binary, e, notFoundHint), "", true);
        }
    }

    private static String notFound(String binary, IOException e, String hint) {
        return "%s not found on PATH (%s)%s".formatted(binary, e.getMessage(), hint);
    }

    /**
     * Waits for {@code p} and classifies how it ended. Its output is drained on a separate virtual thread: a child that
     * prints more than the pipe holds would otherwise block and look hung, and {@link java.io.InputStream#readAllBytes()}
     * read inline would block past the bounded {@link Process#waitFor(Duration)} on a binary that never exits. A
     * process the binary left behind can hold its output open, so the wait for the rest of it ends at {@code outputWait}.
     */
    private static CapturedResult outcomeOf(Process p, String binary, String commandLine, String logLabel,
                                            Duration outputWait) {
        var captured = new AtomicReference<>("");
        var drainer = Thread.ofVirtual().start(() -> {
            try (var in = p.getInputStream()) {
                captured.set(new String(in.readAllBytes(), StandardCharsets.UTF_8));
            } catch (IOException _) {
                // Process died mid-read (e.g. destroyForcibly on timeout) — keep
                // whatever was captured; classification comes from waitFor below.
            }
        });
        try {
            if (!p.waitFor(PROBE_TIMEOUT)) {
                p.destroyForcibly();
                drainer.join(Duration.ofSeconds(1));
                return new CapturedResult(false, "%s did not exit within %ds".formatted(commandLine, PROBE_TIMEOUT.toSeconds()),
                        captured.get(), false);
            }
            drainer.join(outputWait);
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            return new CapturedResult(false, "interrupted while probing " + binary, "", false);
        }
        int code = p.exitValue();
        if (code != 0) {
            return new CapturedResult(false, "%s exited %d".formatted(commandLine, code), captured.get(), false);
        }
        Logger.info("%s: %s available on PATH".formatted(logLabel, binary));
        return new CapturedResult(true, "available", captured.get(), false);
    }

    /**
     * Run {@code <binary> <versionArg>} and classify the outcome.
     *
     * @param binary       the executable to look up on PATH (e.g. {@code "ffmpeg"})
     * @param versionArg   the version flag (e.g. {@code "-version"})
     * @param logLabel     prefix for the success log line (e.g. {@code "FfmpegProbe"})
     * @param notFoundHint trailing hint appended to the "not found on PATH" reason
     *                     when the binary is absent (empty string for none)
     */
    public static Result probeOnPath(String binary, String versionArg, String logLabel, String notFoundHint) {
        return probeOnPath(binary, binary, versionArg, logLabel, notFoundHint);
    }

    /**
     * As {@link #probeOnPath(String, String, String, String)}, launching {@code program} in place of {@code binary}: a
     * test's stand-in for it ({@link UvProbe#callWithStandInForTest}). The reasons still name {@code binary}.
     */
    public static Result probeOnPath(String program, String binary, String versionArg, String logLabel,
            String notFoundHint) {
        return probeOnPath(new ProcessBuilder(program, versionArg), binary, versionArg, logLabel, notFoundHint);
    }

    /**
     * As {@link #probeOnPath(String, String, String, String)}, starting {@code pb}, a builder for
     * {@code binary versionArg} that its caller made: {@link services.transcription.FfmpegProbe} takes one from
     * {@link services.transcription.FfmpegProcess}, so a test's stand-in ffmpeg answers the probe too.
     */
    public static Result probeOnPath(ProcessBuilder pb, String binary, String versionArg, String logLabel,
            String notFoundHint) {
        SubprocessEnv.apply(pb);
        pb.redirectErrorStream(true);
        try {
            var ran = outcomeOf(pb.start(), binary, binary + " " + versionArg, logLabel, Duration.ZERO);
            return new Result(ran.available(), ran.reason(), ran.missing());
        } catch (IOException e) {
            return new Result(false, notFound(binary, e, notFoundHint), true);
        }
    }
}
