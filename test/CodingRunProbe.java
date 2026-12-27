import tools.ClaudeAdapter;
import tools.HarnessSandbox;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * A shell command started the way {@code SubagentAcpRunner} starts a coding harness under
 * {@code subagent.acp.sandbox=true}: wrapped by {@link HarnessSandbox#wrap} with a harness's allowances, in its run
 * folder, which is the write root. The caller sets {@link HarnessSandbox#ACP_SANDBOX_KEY} and clears it afterwards.
 */
public final class CodingRunProbe {

    /** The allowances Claude Code declares, as a run of it gets them. */
    public static final List<String> CLAUDE = new ClaudeAdapter().sandboxAllowances();

    private CodingRunProbe() {}

    /** How a run ended and what it printed, its error output included. */
    public record Outcome(int exit, String output) {
        public List<String> lines() {
            return output.lines().toList();
        }
    }

    /** {@code script} confined as a coding run whose harness declares {@code allowances}. */
    public static Outcome confined(Path folder, List<String> allowances, String script) throws Exception {
        return start(HarnessSandbox.wrap(List.of("/bin/sh", "-c", script), folder.toFile(), allowances,
                HarnessSandbox.ACP_SANDBOX_KEY, false), folder);
    }

    /** {@code script} started with no sandbox at all: the control. */
    public static Outcome unconfined(Path folder, String script) throws Exception {
        return start(List.of("/bin/sh", "-c", script), folder);
    }

    /** {@code argv}, wrapped already, started in {@code folder}, for a test that changes something in between. */
    public static Outcome start(List<String> argv, Path folder) throws Exception {
        // To a file, not a pipe: a process the run left behind would hold a pipe open.
        var output = Files.createTempFile("jf682-run", ".out");
        try {
            var process = new ProcessBuilder(new ArrayList<>(argv)).directory(folder.toFile()).redirectErrorStream(true)
                    .redirectOutput(output.toFile()).start();
            if (!process.waitFor(Duration.ofSeconds(90))) {
                process.destroyForcibly();
                throw new AssertionError("the run did not finish within 90 s: " + Files.readString(output));
            }
            return new Outcome(process.exitValue(), Files.readString(output));
        } finally {
            Files.deleteIfExists(output);
        }
    }
}
