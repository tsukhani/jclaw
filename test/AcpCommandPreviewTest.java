import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import tools.AcpCommandPreview;
import tools.HarnessModel;

import java.util.List;

/**
 * The Coding panel's read-only preview of what a {@code runtime="acp"} spawn launches.
 * Drives {@link AcpCommandPreview#of} rather than {@code current()} so the assertions
 * don't depend on which harness adapters happen to be on the host's PATH.
 */
class AcpCommandPreviewTest extends UnitTest {

    private static final List<String> CLAUDE = List.of("claude", "-p");
    private static final HarnessModel OLLAMA =
            new HarnessModel("ollama", "http://localhost:11434/v1", "k", "qwen3.5:9b");

    @Test
    void withNoOverrideTheLaunchIsTheConfiguredCommandInBypassMode() {
        var p = AcpCommandPreview.of("claude", CLAUDE, null, null, false);
        assertEquals("claude -p", p.command());
        assertEquals("claude -p --permission-mode bypassPermissions", p.effective());
        assertEquals(List.of(), p.env());
        assertNull(p.rejection());
        assertFalse(p.acpAdapter());
        assertEquals("bypassPermissions", p.permissionMode());
    }

    @Test
    void anUnsetCommandPreviewsNothing() {
        var p = AcpCommandPreview.of("claude", List.of(), null, null, true);
        assertEquals("", p.command());
        assertEquals("", p.effective());
        assertEquals(List.of(), p.env());
        assertNull(p.permissionMode());
    }

    @Test
    void claudeTakesTheModelFlagOnTheWrapperAndTheEndpointInEnv() {
        var p = AcpCommandPreview.of("claude", CLAUDE, OLLAMA, null, false);
        assertEquals("claude -p --permission-mode bypassPermissions --model qwen3.5:9b", p.effective());
        assertEquals(List.of("ANTHROPIC_MODEL", "ANTHROPIC_BASE_URL", "ANTHROPIC_AUTH_TOKEN"), p.env());
        assertNull(p.rejection());
    }

    @Test
    void theAcpAdapterReplacesTheCommandAndCarriesTheModelInEnvInstead() {
        var p = AcpCommandPreview.of("claude", CLAUDE, OLLAMA, "claude-agent-acp", false);
        assertEquals("claude-agent-acp", p.effective(),
                "claude-agent-acp has no model or mode flag: the env carries the override, the session takes the mode");
        assertTrue(p.acpAdapter());
        assertEquals("bypassPermissions", p.permissionMode());
        assertTrue(p.env().contains("ANTHROPIC_MODEL"));
        // The configured command is still reported so the panel can show both.
        assertEquals("claude -p", p.command());
    }

    /** JF-1249: as root, Claude Code takes bypassPermissions only when marked sandboxed, which the preview names. */
    @Test
    void aJclawRunningAsRootMarksOnlyClaudeSandboxed() {
        assertEquals(List.of("ANTHROPIC_MODEL", "ANTHROPIC_BASE_URL", "ANTHROPIC_AUTH_TOKEN", "IS_SANDBOX"),
                AcpCommandPreview.of("claude", CLAUDE, OLLAMA, null, true).env());
        assertEquals(List.of("IS_SANDBOX"), AcpCommandPreview.of("claude", CLAUDE, null, "claude-agent-acp", true).env());
        var codex = AcpCommandPreview.of("codex", List.of("codex", "exec"), null, null, true);
        assertEquals(List.of(), codex.env());
        assertEquals("codex exec", codex.effective());
        assertNull(codex.permissionMode());
    }

    @Test
    void codexCarriesItsProviderAsAnInlineTomlBlock() {
        var p = AcpCommandPreview.of("codex", List.of("codex", "exec"), OLLAMA, null);
        assertTrue(p.effective().startsWith("codex exec -m qwen3.5:9b -c model_provider=jclaw"),
                "effective was: " + p.effective());
        assertTrue(p.effective().contains("model_providers.jclaw.wire_api=\"responses\""),
                "effective was: " + p.effective());
    }

    @Test
    void aModelOnlyOverrideLeavesTheHarnessOnItsOwnEndpoint() {
        var p = AcpCommandPreview.of("gemini", List.of("gemini", "-p"),
                new HarnessModel(null, null, null, "gemini-3-flash"), null);
        assertEquals("gemini -p -m gemini-3-flash", p.effective());
        assertEquals(List.of(), p.env());
        assertNull(p.permissionMode(), "JClaw leaves another harness's mode to it");
    }

    @Test
    void opencodeOnTheWrapperRejectsAModelOnlyOverrideAndLaunchesUnchanged() {
        var p = AcpCommandPreview.of("opencode", List.of("opencode", "run"),
                new HarnessModel(null, null, null, "qwen3.5:9b"), null);
        assertEquals("harness 'opencode' takes no model override from JClaw; set its model in the harness's own configuration.",
                p.rejection());
        assertEquals("opencode run", p.effective());
        assertEquals(List.of(), p.env());
    }

    @Test
    void opencodeOverAcpAcceptsAModelOnlyOverrideWithoutLaunchFlags() {
        var p = AcpCommandPreview.of("opencode", List.of("opencode", "run"),
                new HarnessModel(null, null, null, "claude-haiku-4-5"), "opencode acp", false);
        assertNull(p.rejection());
        assertEquals("opencode acp", p.effective());
        assertEquals(List.of(), p.env());
        assertTrue(p.acpAdapter());
    }

    @Test
    void geminiRefusesAnEndpointOverrideRatherThanMistranslateIt() {
        var p = AcpCommandPreview.of("gemini", List.of("gemini", "-p"), OLLAMA, null);
        assertNotNull(p.rejection());
        assertEquals("gemini -p", p.effective());
    }
}
