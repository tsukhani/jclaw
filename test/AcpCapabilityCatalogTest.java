import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import services.AcpCapabilityCatalog;
import services.AcpHarnessProbe;

class AcpCapabilityCatalogTest extends UnitTest {

    @AfterEach
    void clearLaunchCommands() {
        AcpCapabilityCatalog.clearLaunchCommandsForTest();
    }

    @Test
    void opencodeAcpLaunchesOverStdioWhenItsBinaryIsAvailable() {
        AcpCapabilityCatalog.setLaunchCommandForTest("opencode", "opencode acp");

        assertEquals("opencode acp", AcpCapabilityCatalog.stdioAcpLaunchCommand("opencode"));
    }

    @Test
    void antigravitysButtonFillsInTheAcpCommandItsRunsLaunch() {
        AcpCapabilityCatalog.setLaunchCommandForTest("antigravity", "agy acp");

        assertEquals("agy acp", AcpCapabilityCatalog.stdioAcpLaunchCommand("antigravity"));
        assertEquals(new AcpHarnessProbe.Harness("antigravity", "agy", "agy acp", "Antigravity"),
                AcpHarnessProbe.HARNESSES.stream().filter(h -> h.id().equals("antigravity")).findFirst().orElseThrow());
        assertEquals(new AcpCapabilityCatalog.Classification("native", "Speaks ACP natively — agy acp"),
                AcpCapabilityCatalog.classify("antigravity", true));
    }
}
