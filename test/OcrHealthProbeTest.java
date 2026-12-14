import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import play.Play;
import play.test.UnitTest;
import services.OcrHealthProbe;
import services.ProbeCache;
import utils.AppClock;
import utils.TikaHolder;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;

/**
 * Drives {@link OcrHealthProbe} through a stand-in {@code tesseract} that {@code ocr.tesseract.path} points at: the
 * probe forks it, which crosses a process boundary, while the cache runs for real.
 */
class OcrHealthProbeTest extends UnitTest {

    private static final Instant T0 = Instant.parse("2026-12-14T09:00:00Z");

    @TempDir
    Path dir;

    private String savedPath;

    @BeforeEach
    void pointOcrAtAStandIn() {
        savedPath = Play.configuration.getProperty(TikaHolder.OCR_PATH_KEY);
        Play.configuration.setProperty(TikaHolder.OCR_PATH_KEY, dir.toString());
        OcrHealthProbe.setForTest(null);
    }

    @AfterEach
    void putBackTheHostsTesseract() {
        if (savedPath == null) Play.configuration.remove(TikaHolder.OCR_PATH_KEY);
        else Play.configuration.setProperty(TikaHolder.OCR_PATH_KEY, savedPath);
        OcrHealthProbe.setForTest(null);
    }

    @Test
    void aTesseractRepairedWhileJclawRunsIsSeenOnceTheRetryWindowHasPassed() throws Exception {
        var tesseract = standIn("exit 1");
        var broken = new OcrHealthProbe.ProbeResult(false, null, tesseract + " --version exited 1");
        assertEquals(broken, at(T0));

        standIn("echo 'tesseract 5.5.1'");
        var retry = T0.plus(ProbeCache.RETRY_FAILED_AFTER);
        assertEquals(broken, at(retry.minusMillis(1)));
        assertEquals(new OcrHealthProbe.ProbeResult(true, "tesseract 5.5.1", null), at(retry));
    }

    @Test
    void aWorkingTesseractIsNotProbedAgain() throws Exception {
        standIn("echo 'tesseract 5.5.1'");
        var working = new OcrHealthProbe.ProbeResult(true, "tesseract 5.5.1", null);
        assertEquals(working, at(T0));

        standIn("exit 1");
        assertEquals(working, at(T0.plus(Duration.ofDays(1))));
    }

    private Path standIn(String body) throws Exception {
        var script = dir.resolve("tesseract");
        var next = dir.resolve("tesseract.next");
        Files.writeString(next, "#!/bin/sh\n" + body + "\n");
        Files.setPosixFilePermissions(next, PosixFilePermissions.fromString("rwx------"));
        Files.move(next, script, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        return script;
    }

    private static OcrHealthProbe.ProbeResult at(Instant when) {
        return AppClock.callWith(Clock.fixed(when, ZoneOffset.UTC), OcrHealthProbe::current);
    }
}
