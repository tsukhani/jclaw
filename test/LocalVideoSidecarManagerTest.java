import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import services.ConfigService;
import services.EventLogger;
import services.LocalSidecarDaemon;
import services.UvProbe;
import services.videogen.LocalVideoSidecarManager;
import services.videogen.VideoGenerationException;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Which engine answers once {@link LocalVideoSidecarManager#ensureRunning} returns. A stub plays the sidecar a dead
 * JVM left on the port, and a stand-in process plays the one the manager launches.
 */
class LocalVideoSidecarManagerTest extends UnitTest {

    private static final String PORT_KEY = "videogen.local.port";
    private static final String STARTUP_KEY = "videogen.local.startupTimeoutSeconds";

    private LeftoverSidecar orphan;
    private int port;

    @BeforeEach
    void setup() throws IOException {
        port = LeftoverSidecar.freePort();
        ConfigService.set(PORT_KEY, String.valueOf(port));
        ConfigService.set(STARTUP_KEY, "20");
        UvProbe.setForTest(new UvProbe.ProbeResult(true, "forced available in test"));
    }

    @AfterEach
    void tearDown() {
        LocalVideoSidecarManager.stop();
        if (orphan != null) orphan.close();
        UvProbe.setForTest(null);
        ConfigService.delete(PORT_KEY);
        ConfigService.delete(STARTUP_KEY);
    }

    @Test
    void anOrphanOnAnotherEngineIsShutDownAndReplaced() throws Exception {
        startOrphan("ltx", 200, true);

        var baseUrl = ensureRunning("wan-5b");

        assertEquals("http://127.0.0.1:" + port, baseUrl);
        assertEquals("wan-5b", servedEngine(), "the engine answering once ensureRunning returns");
        assertEquals(1, orphan.shutdowns());
        assertEquals(videoSidecarToken(), orphan.shutdownToken());
    }

    @Test
    void aSidecarAlreadyOnTheRequestedEngineIsReusedWithoutAStopOrALaunch() throws Exception {
        startOrphan("wan-5b", 200, true);
        var baseUrl = new AtomicReference<String>();

        var launches = launchesDuring(() -> baseUrl.set(ensureRunning("wan-5b")));

        assertEquals("http://127.0.0.1:" + port, baseUrl.get());
        assertEquals(List.of(), launches);
        assertEquals(0, orphan.shutdowns());
    }

    @Test
    void anOrphanThatIsRenderingIsLeftToFinishAndTheSwitchIsRefused() throws Exception {
        startOrphan("ltx", 409, false);

        assertRefused("video sidecar is busy with a job on 'ltx' — retry on 'wan-5b' once it finishes");
    }

    @Test
    void anOrphanWithoutTheShutdownRouteIsNeverUsedUnderTheNewEnginesName() throws Exception {
        startOrphan("ltx", 404, false);

        assertRefused(stillThere());
    }

    @Test
    void anOrphanThatAcceptsTheShutdownButStaysUpIsNeverUsedUnderTheNewEnginesName() throws Exception {
        startOrphan("ltx", 200, false);

        assertRefused("video sidecar on port " + port + " serves 'ltx', not 'wan-5b', and is still finishing its work"
                + " after it was asked to stop — retry shortly, or stop that process");
    }

    @Test
    void switchingEngineStopsTheSidecarThisJvmStartedAndLaunchesTheNewOne() throws Exception {
        ensureRunning("ltx");
        assertEquals("ltx", servedEngine());

        ensureRunning("wan-5b");

        assertEquals("wan-5b", servedEngine());
    }

    /** Derived from the display name, so a daemon of the same name holds the manager's own token. */
    private static String videoSidecarToken() {
        return new LocalSidecarDaemon(new LocalSidecarDaemon.Config(
                "sidecar/video", "data/none", "test.sidecar.jf1134", 0, 5,
                "test", "test-sidecar", "video sidecar", "test feature", "hint", RuntimeException::new)).authToken();
    }

    private String stillThere() {
        return "video sidecar on port " + port + " serves 'ltx', not 'wan-5b', and did not stop when asked — "
                + "stop that process, or retry once its idle timeout has ended it";
    }

    /** A switch from the orphan's engine throws {@code message}, launches nothing and leaves the orphan answering. */
    private void assertRefused(String message) throws IOException {
        var thrown = new AtomicReference<VideoGenerationException>();

        var launches = launchesDuring(() -> thrown.set(
                assertThrows(VideoGenerationException.class, () -> ensureRunning("wan-5b"))));

        assertEquals(message, thrown.get().getMessage());
        assertEquals(List.of(), launches);
        assertEquals(1, orphan.shutdowns());
        assertEquals("ltx", servedEngine());
    }

    private String ensureRunning(String engine) {
        return LocalSidecarDaemon.callWithLaunchCommandForTest(
                LeftoverSidecar.launchCommand(port, engine),
                () -> LocalVideoSidecarManager.ensureRunning(engine));
    }

    private static List<String> launchesDuring(Runnable body) {
        return EventLogger.captureForTest(body).stream()
                .map(EventLogger.Captured::message)
                .filter(m -> m.startsWith("video sidecar starting"))
                .toList();
    }

    private String servedEngine() throws IOException {
        return LeftoverSidecar.servedModel(port);
    }

    /** Answers /shutdown with {@code shutdownStatus}, then exits if {@code exits}. */
    private void startOrphan(String engine, int shutdownStatus, boolean exits) throws IOException {
        orphan = new LeftoverSidecar(port, engine, shutdownStatus, exits ? Duration.ZERO : null);
    }
}
