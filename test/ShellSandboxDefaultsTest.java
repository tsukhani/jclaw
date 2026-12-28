import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import services.ConfigService;
import tools.HarnessSandbox;
import tools.ShellExecTool;

/** What a class leaves in the {@code exec} settings reaches the next one in its JVM, even past a database reset. */
class ShellSandboxDefaultsTest extends UnitTest {

    private static final String ALLOWLIST = "shell.allowlist";
    private static final String GLOBAL_PATHS = "agent.main.shell.allowGlobalPaths";

    @AfterEach
    void putBack() {
        ConfigService.set(ALLOWLIST, ShellExecTool.DEFAULT_ALLOWLIST);
        ConfigService.delete(GLOBAL_PATHS);
        ShellSandboxDefaults.reset();
    }

    @Test
    void aResetPutsBackTheCommandsAndPathsTheMainAgentMayUse() {
        ConfigService.set(ALLOWLIST, "stat,ls");
        ConfigService.set(GLOBAL_PATHS, "true");
        ConfigService.set(HarnessSandbox.SHELL_SANDBOX_KEY, "true");

        ShellSandboxDefaults.reset();

        assertEquals(ShellExecTool.DEFAULT_ALLOWLIST, ConfigService.get(ALLOWLIST));
        assertNull(ConfigService.get(GLOBAL_PATHS));
        assertEquals("", ConfigService.get(HarnessSandbox.SHELL_SANDBOX_KEY));
    }
}
