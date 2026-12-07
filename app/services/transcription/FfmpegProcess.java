package services.transcription;

import utils.SubprocessEnv;

import java.lang.ScopedValue.CallableOp;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * How JClaw starts every {@code ffmpeg} and {@code ffprobe} run over media, which a sender on any channel supplies, a
 * guest's included: the child gets JClaw's environment without what {@link SubprocessEnv#isSensitive} names, so a
 * parser defect a crafted file reaches finds no {@code PLAY_SECRET} or {@code JCLAW_ADMIN_PASSWORD} to leak. The
 * {@code shell.sandbox} wrap hides {@code certs/} but hands its child whatever environment it was started with. The
 * {@code ffmpeg -version} probe ({@link FfmpegProbe}) starts through {@link services.ExecutableProbeSupport} instead,
 * which applies the same filter.
 */
public final class FfmpegProcess {

    private record StandIns(Map<String, Path> programs, Map<String, String> hostVariables) {}

    private static final ScopedValue<StandIns> STAND_INS_FOR_TEST = ScopedValue.newInstance();

    private FfmpegProcess() {}

    /**
     * A builder for {@code argv}, an ffmpeg or ffprobe command line, bare or as {@code tools.HarnessSandbox.wrap}
     * returns it.
     */
    public static ProcessBuilder builder(List<String> argv) {
        var standIns = STAND_INS_FOR_TEST.isBound() ? STAND_INS_FOR_TEST.get() : null;
        var pb = new ProcessBuilder(standIns == null ? argv : swapped(argv, standIns.programs()));
        if (standIns != null) pb.environment().putAll(standIns.hostVariables());
        SubprocessEnv.apply(pb);
        return pb;
    }

    private static List<String> swapped(List<String> argv, Map<String, Path> programs) {
        var out = new ArrayList<>(argv);
        for (int i = 0; i < out.size(); i++) {
            var standIn = programs.get(out.get(i));
            if (standIn != null) {
                out.set(i, standIn.toString());
                break;
            }
        }
        return out;
    }

    /**
     * Test seam (JF-738): while {@code body} runs on this thread, a launch runs the program {@code programs} maps its
     * name ({@code ffmpeg}, {@code ffprobe}) to in place of the one on {@code PATH}, and starts from JClaw's
     * environment with {@code hostVariables} added, standing in for what JClaw's own parent exported, as
     * {@code jclaw.sh} exports {@code certs/.env}. {@code CapabilityRulesTest} fails the build if anything in
     * {@code app/} calls it.
     */
    public static <T, X extends Throwable> T callWithStandInsForTest(Map<String, Path> programs,
            Map<String, String> hostVariables, CallableOp<T, X> body) throws X {
        return ScopedValue.where(STAND_INS_FOR_TEST, new StandIns(Map.copyOf(programs), Map.copyOf(hostVariables)))
                .call(body);
    }
}
