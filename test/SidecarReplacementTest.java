import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import play.test.UnitTest;
import services.ConfigService;
import services.EventLogger;
import services.FetchSidecarManager;
import services.LocalSidecarDaemon;
import services.StealthSidecarManager;
import services.UvProbe;
import services.scrape.ScrapeSidecarException;
import services.transcription.AsrSidecarManager;
import services.transcription.DiarizeSidecarManager;
import services.tts.TtsSidecarManager;

import java.io.IOException;
import java.net.ConnectException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/**
 * A sidecar a dead JVM left running under another identity is gone before its replacement is launched, for the managers
 * whose sidecar has a fixed identity or, for fetch, a pinned profile. {@link LocalVideoSidecarManagerTest} has video's.
 */
class SidecarReplacementTest extends UnitTest {

    enum Manager {
        ASR("transcription.asr.local", "asr", AsrSidecarManager::ensureRunning, AsrSidecarManager::stop),
        DIARIZE("transcription.diarization.local", "diarize", DiarizeSidecarManager::ensureRunning,
                DiarizeSidecarManager::stop),
        TTS("tts.local", "tts", TtsSidecarManager::ensureRunning, TtsSidecarManager::stop),
        STEALTH("web_scrape.stealth", "patchright-chromium", StealthSidecarManager::ensureRunning,
                StealthSidecarManager::stop),
        FETCH("web_scrape.impersonate", "chrome", FetchSidecarManager::ensureRunning, FetchSidecarManager::stop);

        final String prefix;
        final String identity;
        final Supplier<String> ensureRunning;
        final Runnable stop;

        Manager(String prefix, String identity, Supplier<String> ensureRunning, Runnable stop) {
            this.prefix = prefix;
            this.identity = identity;
            this.ensureRunning = ensureRunning;
            this.stop = stop;
        }
    }

    private int port;

    @BeforeEach
    void setup() throws IOException {
        port = LeftoverSidecar.freePort();
        for (var manager : Manager.values()) {
            ConfigService.set(manager.prefix + ".port", String.valueOf(port));
            ConfigService.set(manager.prefix + ".startupTimeoutSeconds", "20");
        }
        UvProbe.setForTest(new UvProbe.ProbeResult(true, "forced available in test"));
    }

    @AfterEach
    void tearDown() {
        UvProbe.setForTest(null);
        for (var manager : Manager.values()) {
            manager.stop.run();
            ConfigService.delete(manager.prefix + ".port");
            ConfigService.delete(manager.prefix + ".startupTimeoutSeconds");
        }
    }

    @ParameterizedTest
    @EnumSource
    void aLeftoverSidecarHasStoppedAnsweringBeforeItsReplacementIsLaunched(Manager manager) throws Exception {
        try (var leftover = new LeftoverSidecar(port, "an-earlier-release", 200, 3)) {
            var baseUrl = new AtomicReference<String>();

            var launches = launchesDuring(() -> baseUrl.set(ensureRunning(manager)));

            assertEquals("http://127.0.0.1:" + port, baseUrl.get());
            assertEquals(manager.identity, LeftoverSidecar.servedModel(port), "what answers once ensureRunning returns");
            assertEquals(1, launches);
            assertEquals(1, leftover.shutdowns());
            assertFalse(leftover.answeredBesideReplacement(), "launched before the old one had stopped answering");
        }
    }

    /** A fetch sidecar finishes its fetches, for up to 45 s, before it exits. */
    @Test
    void aSidecarStillFinishingItsWorkIsNotReplacedYetAndTheNextRequestReplacesIt() throws Exception {
        try (var leftover = new LeftoverSidecar(port, "chrome146", 200, null)) {
            var thrown = new AtomicReference<ScrapeSidecarException>();

            var launches = launchesDuring(() -> thrown.set(
                    assertThrows(ScrapeSidecarException.class, () -> ensureRunning(Manager.FETCH))));

            assertEquals("fetch sidecar on port " + port + " serves 'chrome146', not 'chrome', and is still finishing its"
                    + " work after it was asked to stop — retry shortly, or stop that process", thrown.get().getMessage());
            assertEquals(0, launches);
            assertEquals("chrome146", LeftoverSidecar.servedModel(port));
            assertEquals(1, leftover.shutdowns());
        }

        ensureRunning(Manager.FETCH);

        assertEquals("chrome", LeftoverSidecar.servedModel(port), "a refusal starts no cooldown");
    }

    @Test
    void aStopWhileTheOldSidecarIsStillEndingLeavesNoNewOneRunning() throws Exception {
        try (var leftover = new LeftoverSidecar(port, "chrome146", 200, null);
             var starts = Executors.newVirtualThreadPerTaskExecutor()) {
            var start = starts.submit(() -> ensureRunning(Manager.FETCH));
            AwaitFixture.await().untilAsserted(() -> assertEquals(1, leftover.shutdowns()));

            FetchSidecarManager.stop();
            leftover.close();

            var thrown = assertThrows(ExecutionException.class, () -> start.get(20, TimeUnit.SECONDS));
            assertEquals("fetch sidecar startup was canceled by a concurrent stop", thrown.getCause().getMessage());
            assertThrows(ConnectException.class, () -> LeftoverSidecar.servedModel(port));
        }
    }

    @Test
    void askingWhetherTheVoiceSidecarRunsStopsNothing() throws Exception {
        try (var leftover = new LeftoverSidecar(port, "an-earlier-release", 200, 0)) {
            assertFalse(TtsSidecarManager.isRunning());
            assertEquals(0, leftover.shutdowns());
        }
    }

    private String ensureRunning(Manager manager) {
        return LocalSidecarDaemon.callWithLaunchCommandForTest(
                LeftoverSidecar.launchCommand(port, manager.identity), manager.ensureRunning);
    }

    private static long launchesDuring(Runnable body) {
        return EventLogger.captureForTest(body).stream()
                .map(EventLogger.Captured::message)
                .filter(m -> m.contains(" starting (model="))
                .count();
    }
}
