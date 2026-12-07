import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import services.ExecutableProbeSupport;

/**
 * {@link ExecutableProbeSupport#probeCapturing} must classify + capture output
 * under a bounded wait, so a binary that accepts the invocation but never exits
 * yields an unavailable result instead of hanging the caller (the synchronous
 * boot probe {@link jobs.TesseractProbeJob} via {@link services.OcrHealthProbe}).
 */
class ExecutableProbeSupportTest extends UnitTest {

    @Test
    void capturesOutputAndReportsAvailableForARunningBinary() {
        // `echo hello` prints its arg and exits 0 on every supported platform.
        var r = ExecutableProbeSupport.probeCapturing("echo", "hello", "");
        assertTrue(r.available(), "echo exits 0 -> available");
        assertEquals("available", r.reason());
        assertEquals("hello", r.output().trim(), "combined stdout is captured for the caller");
    }

    @Test
    void reportsUnavailableWhenBinaryIsAbsentFromPath() {
        var r = ExecutableProbeSupport.probeCapturing(
                "jclaw-no-such-binary-xyz", "--version", " — install it");
        assertFalse(r.available());
        assertTrue(r.reason().contains("not found on PATH"),
                "IOException from start() maps to a not-found reason, not a thrown exception");
        assertTrue(r.reason().contains("install it"), "the not-found hint is appended");
    }

    /** JF-738: {@code FfmpegProbe} starts {@code ffmpeg -version} through here, so a probe gets no secrets either. */
    @Test
    void aProbeStartsWithoutJclawsSecretsInItsEnvironment() {
        assertNotNull(System.getenv("PLAY_SECRET"), "Gradle's test task gives every test JVM a PLAY_SECRET");

        assertEquals(new ExecutableProbeSupport.Result(false, "/usr/bin/printenv PLAY_SECRET exited 1"),
                ExecutableProbeSupport.probeOnPath("/usr/bin/printenv", "PLAY_SECRET", "test", ""));
        assertEquals(new ExecutableProbeSupport.CapturedResult(false, "/usr/bin/printenv PLAY_SECRET exited 1", ""),
                ExecutableProbeSupport.probeCapturing("/usr/bin/printenv", "PLAY_SECRET", ""));
    }

    @Test
    void aProbeKeepsJclawsOrdinaryVariables() {
        assertEquals(new ExecutableProbeSupport.Result(true, "available"),
                ExecutableProbeSupport.probeOnPath("/usr/bin/printenv", "PATH", "test", ""));
        assertEquals(new ExecutableProbeSupport.CapturedResult(true, "available", System.getenv("PATH") + "\n"),
                ExecutableProbeSupport.probeCapturing("/usr/bin/printenv", "PATH", ""));
    }

    @Test
    void boundsAHangingBinaryInsteadOfBlockingForever() {
        // `sleep 300` accepts the invocation but never exits within the probe
        // window; the bounded waitFor + destroyForcibly must return promptly.
        long start = System.currentTimeMillis();
        var r = ExecutableProbeSupport.probeCapturing("sleep", "300", "");
        long elapsedSeconds = (System.currentTimeMillis() - start) / 1000;

        assertFalse(r.available(), "a binary that never exits is not available");
        assertTrue(r.reason().contains("did not exit within"),
                "the timeout branch classifies the hang");
        assertTrue(elapsedSeconds < 60,
                "must return near the probe timeout, not block on the child's full runtime");
    }
}
