import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import play.test.UnitTest;
import services.ProbeCache;
import services.transcription.FfmpegProbe;
import services.transcription.FfmpegProcess;
import utils.AppClock;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Drives {@link FfmpegProbe} through a stand-in {@code ffmpeg} ({@link FfmpegProcess#callWithStandInsForTest}): the
 * probe starts it, which crosses a process boundary, while the cache runs for real.
 */
class FfmpegProbeTest extends UnitTest {

    private static final Instant T0 = Instant.parse("2026-12-14T09:00:00Z");

    @TempDir
    Path dir;

    @BeforeEach
    void startFromAProbeThatHasNotRun() {
        FfmpegProbe.setForTest(null);
    }

    @AfterEach
    void leaveTheHostsFfmpegToBeProbed() {
        FfmpegProbe.setForTest(null);
    }

    @Test
    void anFfmpegRepairedWhileJclawRunsIsAvailableOnceTheRetryWindowHasPassed() throws Exception {
        var ffmpeg = standIn("exit 134");
        assertFalse(at(T0, ffmpeg, FfmpegProbe::isAvailable));
        assertEquals(new FfmpegProbe.ProbeResult(false, "ffmpeg -version exited 134"), FfmpegProbe.lastResult());

        standIn("exit 0");
        var retry = T0.plus(ProbeCache.RETRY_FAILED_AFTER);
        assertFalse(at(retry.minusMillis(1), ffmpeg, FfmpegProbe::isAvailable));
        assertTrue(at(retry, ffmpeg, FfmpegProbe::isAvailable));
        assertEquals(new FfmpegProbe.ProbeResult(true, "available"), FfmpegProbe.lastResult());
    }

    @Test
    void aWorkingFfmpegIsNotProbedAgain() throws Exception {
        var ffmpeg = standIn("exit 0");
        assertTrue(at(T0, ffmpeg, FfmpegProbe::isAvailable));

        standIn("exit 134");
        assertTrue(at(T0.plus(Duration.ofDays(1)), ffmpeg, FfmpegProbe::isAvailable));
        assertEquals(new FfmpegProbe.ProbeResult(true, "available"), FfmpegProbe.lastResult());
    }

    private Path standIn(String body) throws Exception {
        var script = dir.resolve("ffmpeg");
        var next = dir.resolve("ffmpeg.next");
        Files.writeString(next, "#!/bin/sh\n" + body + "\n");
        Files.setPosixFilePermissions(next, PosixFilePermissions.fromString("rwx------"));
        Files.move(next, script, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        return script;
    }

    private static <T> T at(Instant when, Path ffmpeg, Supplier<T> read) {
        return FfmpegProcess.callWithStandInsForTest(Map.of("ffmpeg", ffmpeg), Map.of(),
                () -> AppClock.callWith(Clock.fixed(when, ZoneOffset.UTC), read::get));
    }
}
