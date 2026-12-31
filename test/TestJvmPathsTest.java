import memory.graph.GraphStore;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LoggerContext;
import org.apache.logging.log4j.core.appender.RollingFileAppender;
import org.junit.jupiter.api.Test;
import play.Play;
import play.test.UnitTest;
import services.RestartService;
import services.SystemEvents;
import services.TailscaleFunnel;
import services.WireGuardAccess;
import services.WireGuardReconnect;
import tools.DiarizeAudioTool;
import utils.TestJvm;

import java.nio.file.Path;

/**
 * Gradle's test task runs the suite in several JVMs over one checkout, so each path a test writes ends in this JVM's
 * number: a path two JVMs shared failed {@code BackgroundProcessesTest} in 2 of 3 runs at 8 JVMs (JF-12). Under
 * {@code play test}, which sets no number, the paths end in 0.
 */
class TestJvmPathsTest extends UnitTest {

    @Test
    void theNumberIsTheOneTheRunnerGaveThisJvm() {
        var given = System.getProperty("play.test.jvm");
        assertEquals(given == null ? "0" : given, TestJvm.number());
    }

    @Test
    void theTestPathsInApplicationConfEndInThisJvmsNumber() {
        var n = TestJvm.number();
        assertEquals("workspace-test/" + n, Play.configuration.getProperty("jclaw.workspace.path"));
        assertEquals("data/jclaw-lucene-test/" + n, Play.configuration.getProperty("jclaw.search.lucenePath"));
        assertEquals("tmp/test-skills/" + n, Play.configuration.getProperty("jclaw.skills.path"));
        assertEquals("tmp/test-skill-kept/" + n, Play.configuration.getProperty("jclaw.skills.keptPath"));
        assertEquals("tmp/test-graph-eval/" + n, Play.configuration.getProperty("grapheval.root"));
        assertEquals("tmp/test-memory-eval/" + n, Play.configuration.getProperty("memoryeval.root"));
        assertEquals("tmp/test-voice-refs/" + n, Play.configuration.getProperty("jclaw.voiceRefs.path"));
        assertEquals("tmp/test-voice-models/" + n, Play.configuration.getProperty("jclaw.voiceModels.path"));
        assertEquals("tmp/test-whatsapp-cobalt/" + n, Play.configuration.getProperty("whatsapp.cobalt.sessionRoot"));
    }

    @Test
    void theTestPathsBuiltInCodeEndInThisJvmsNumber() {
        var n = TestJvm.number();
        assertEquals(Path.of("logs", "restart-test", n, "system-events.json"), relative(SystemEvents.file()));
        assertEquals(Path.of("logs", "restart-test", n, "upgrade-status.json"),
                relative(RestartService.restartFile("upgrade-status.json")));
        assertEquals(Path.of("data", "aot-test", n), relative(RestartService.aotDir()));
        assertEquals(Path.of("tmp", "test-funnel", n, "tailscale-funnel.kept"), relative(TailscaleFunnel.keptFile()));
        assertEquals(Path.of("tmp", "test-wireguard", n, "wireguard.on"), relative(WireGuardAccess.markerFile()));
        assertEquals(Path.of("tmp", "test-wireguard", n, "wireguard-reconnect.owed"),
                relative(WireGuardReconnect.owedFile()));
        assertEquals(Path.of("data", "memory-graph-test", n), relative(GraphStore.get().root()));
        assertEquals(Path.of("tmp", "test-voice-refs", n), DiarizeAudioTool.voiceRefsDir());
    }

    @Test
    void thisJvmLogsToAFileOfItsOwn() {
        var context = (LoggerContext) LogManager.getContext(false);
        var appender = (RollingFileAppender) context.getConfiguration().getAppender("File");
        assertEquals("logs/application-test-" + TestJvm.number() + ".log", appender.getFileName());
    }

    private static Path relative(Path path) {
        return Play.applicationPath.toPath().relativize(path);
    }
}
