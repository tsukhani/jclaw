import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import services.AcpCapabilityCatalog;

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
}
