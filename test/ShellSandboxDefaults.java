import services.ConfigService;
import tools.HarnessSandbox;

/**
 * Puts the {@code exec} sandbox back to its shipped state (JCLAW-1153): {@code shell.sandbox} {@code false},
 * {@code shell.network} {@code allow} and the real sandbox for custom agents. The keys are Config-DB state read on
 * every {@code ShellExecTool.execute}, and the JVM's database outlives a class, so a class that turns the sandbox on
 * would confine the {@code exec} runs of the classes its JVM runs after it. Few of their assertions would notice:
 * most write inside the workspace the sandbox grants, so only a test that reaches outside it fails. Call
 * {@link #reset()}, or {@link #resetUnconfined()}, in {@code @BeforeEach}, and {@link #reset()} in
 * {@code @AfterEach}.
 */
public final class ShellSandboxDefaults {

    private ShellSandboxDefaults() {}

    /** Clear the keys and the override, so each reads its shipped default. */
    public static void reset() {
        HarnessSandbox.setCustomAgentOverrideForTest(HarnessSandbox.CustomAgentOverride.NONE);
        ConfigService.set(HarnessSandbox.SHELL_SANDBOX_KEY, "");
        ConfigService.set(HarnessSandbox.SHELL_NETWORK_KEY, "");
    }

    /**
     * {@link #reset()}, then run a custom agent's {@code exec} unwrapped
     * ({@code HarnessSandbox.CustomAgentOverride.PASSTHROUGH}) until the next {@link #reset()}, for a class whose
     * subject is how {@code exec} behaves rather than confinement: on a host with no working sandbox every such run
     * would be refused.
     */
    public static void resetUnconfined() {
        reset();
        HarnessSandbox.setCustomAgentOverrideForTest(HarnessSandbox.CustomAgentOverride.PASSTHROUGH);
    }
}
