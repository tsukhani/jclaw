import services.ConfigService;
import tools.HarnessSandbox;
import tools.ShellExecTool;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/**
 * Puts the {@code exec} sandbox back to its shipped state (JCLAW-1153): {@code shell.sandbox} {@code false},
 * {@code shell.network} {@code allow}, the shipped {@code shell.allowlist}, {@code shell.macAutomation} off, the Main
 * Agent's global paths off and the real
 * sandbox for custom agents. The keys are Config-DB state read on every {@code ShellExecTool.execute}, and the JVM's
 * database outlives a class, as {@code ConfigService}'s cache outlives a deleted row, so a class that turns the sandbox on
 * would confine the {@code exec} runs of the classes its JVM runs after it. Few of their assertions would notice:
 * most write inside the workspace the sandbox grants, so only a test that reaches outside it fails. Call
 * {@link #reset()}, or {@link #resetUnconfined()}, in {@code @BeforeEach}, and {@link #reset()} in
 * {@code @AfterEach}.
 */
public final class ShellSandboxDefaults {

    /** The folders each macOS wrap made in this JVM since the last {@link #reset()}. */
    private static final List<String> RUN_FOLDERS = Collections.synchronizedList(new ArrayList<>());

    private ShellSandboxDefaults() {}

    /**
     * Clear the keys and the override, so each reads its shipped default, and remove the folders of the macOS runs
     * confined under either key, or approved to edit JClaw, since the last reset, which have ended by now: each stays in
     * the operator's own temp, cache and user folders otherwise (JF-695).
     */
    public static void reset() {
        HarnessSandbox.setCustomAgentOverrideForTest(HarnessSandbox.CustomAgentOverride.NONE);
        ConfigService.set(HarnessSandbox.SHELL_SANDBOX_KEY, "");
        ConfigService.set(HarnessSandbox.SHELL_NETWORK_KEY, "");
        ConfigService.set("shell.allowlist", ShellExecTool.DEFAULT_ALLOWLIST);
        ConfigService.delete("shell.macAutomation");
        ConfigService.delete("agent.main.shell.allowGlobalPaths");
        HarnessSandbox.recordAttachFoldersForTest(RUN_FOLDERS);
        List<String> made;
        synchronized (RUN_FOLDERS) {
            made = List.copyOf(RUN_FOLDERS);
            RUN_FOLDERS.clear();
        }
        if (made.isEmpty()) return;
        var folders = HarnessSandbox.macUserFolders();
        for (var name : made) {
            // An approved self-edit run's Gradle home (JF-339): the production sweep leaves a folder holding files for
            // macOS's dirhelper, three days on.
            var gradle = folders.temp().resolve(name).resolve("gradle");
            if (Files.isDirectory(gradle, LinkOption.NOFOLLOW_LINKS)) {
                try (var files = Files.walk(gradle)) {
                    for (var p : files.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            }
            HarnessSandbox.removeAttachFolders(folders, name);
        }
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
