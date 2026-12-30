import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.Play;
import play.test.UnitTest;
import services.LocalSidecarDaemon;
import services.UpgradeService;
import services.UvProbe;
import utils.TestJvm;

import java.io.File;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.util.List;
import java.util.Map;

/**
 * What a sidecar's environment keeps from the JVM's. A stand-in writes its environment to a file in place of
 * {@code uv run serve.py}.
 */
class SidecarEnvironmentTest extends UnitTest {

    private final String standInDir = "tmp/test-sidecar-env-" + TestJvm.number();

    @BeforeEach
    void setup() throws IOException {
        var dir = new File(Play.applicationPath, standInDir);
        Files.createDirectories(dir.toPath());
        Files.writeString(new File(dir, "serve.py").toPath(), "");
    }

    /**
     * jclaw.sh's Linux start and the image give the JVM {@code MALLOC_ARENA_MAX=2} (JF-1505). A sidecar gained no
     * memory from it, and one of two large-turbo transcription rounds ran 14% slower, so a sidecar starts with
     * glibc's default instead.
     */
    @Test
    void aSidecarIsNotHandedTheJvmsMallocArenaCapAndKeepsTheRestOfItsEnvironment() throws Exception {
        var envFile = new File(Play.applicationPath, standInDir + "/env.txt");
        Files.deleteIfExists(envFile.toPath());
        var daemon = new LocalSidecarDaemon(new LocalSidecarDaemon.Config(
                standInDir, "data/none", "test.sidecar.jf1505", freePort(), 30,
                "test", "test-sidecar", "test sidecar " + System.nanoTime(), "speech-to-text", "hint",
                RuntimeException::new));
        try {
            // Written aside and renamed, so the file is whole once it exists.
            var writesItsEnvironment = List.of("/bin/sh", "-c", "env > \"$0.tmp\" && mv \"$0.tmp\" \"$0\"; exec sleep 30",
                    envFile.getAbsolutePath());
            LocalSidecarDaemon.callWithLaunchCommandForTest(writesItsEnvironment,
                    Map.of("MALLOC_ARENA_MAX", "2", "JF1505_CONTROL", "kept"),
                    () -> daemon.singleFlight(() -> {
                        daemon.spawn("test-model", null);
                        return null;
                    }));
            AwaitFixture.await().untilAsserted(() -> assertTrue(envFile.exists(), "the stand-in never wrote its environment"));

            var seen = Files.readAllLines(envFile.toPath()).stream()
                    .filter(l -> l.startsWith("MALLOC_ARENA_MAX=") || l.startsWith("JF1505_CONTROL=") || l.startsWith("UV_NO_CONFIG=")
                            || l.equals("GIT_CONFIG_GLOBAL=/dev/null"))
                    .sorted().toList();
            assertEquals(UpgradeService.isContainer() ? List.of("GIT_CONFIG_GLOBAL=/dev/null", "JF1505_CONTROL=kept", "UV_NO_CONFIG=1")
                    : List.of("JF1505_CONTROL=kept"), seen);
        } finally {
            daemon.stop();
        }
    }

    /** JF-1746, JF-1747: a package mirror the operator set on their machine still counts, and in a container none is read. */
    @Test
    void uvAndItsGitReadNoUserSettingsInAContainerAndTheOperatorsOnAMachine() {
        assertEquals(Map.of("UV_NO_CONFIG", "1", "GIT_CONFIG_GLOBAL", "/dev/null"), UvProbe.settings(true));
        assertEquals(Map.of(), UvProbe.settings(false));
        assertEquals(UvProbe.settings(UpgradeService.isContainer()), UvProbe.settings());
    }

    private static int freePort() throws IOException {
        try (var s = new ServerSocket()) {
            s.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 1);
            return s.getLocalPort();
        }
    }
}
