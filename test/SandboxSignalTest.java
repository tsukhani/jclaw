import agents.ToolContext;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import models.Agent;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import play.test.Fixtures;
import services.AgentService;
import services.ConfigService;
import tools.HarnessSandbox;
import tools.ShellExecTool;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * JF-303: a signal from a custom agent's {@code exec} reaches only the processes of that same run. A process
 * outside its sandbox, and one an earlier run of its own left in the background, refuse it; {@code exec}
 * stops the second for the agent from outside the sandbox. The same signal sent unconfined is the control. A coding
 * run and {@code main}'s {@code exec} confined under their keys are held to the same rule (JF-682), and so is
 * {@code main}'s fenced {@code exec} on a Linux kernel with Landlock's signal scope (JF-793). Every process signaled
 * here is a throwaway the test starts: a signal aimed at a
 * whole process group is sent only inside a session the test starts for it, never in the test JVM's own.
 */
class SandboxSignalTest extends TransactionalUnitTest {

    private static final String AGENT = "signal-agent";
    private static final List<String> SIGNALS = List.of("0", "HUP", "INT", "QUIT", "USR1", "TERM", "STOP", "KILL");
    private static final Path PERL = Path.of("/usr/bin/perl");

    /** What a launcher in a process group of its own printed, how it ended, and whether the sleep it started is still running. */
    private record GroupOutcome(String output, int exit, int sleepersLeft) {}

    private ShellExecTool tool;
    private Agent agent;
    private final List<Process> started = new ArrayList<>();

    @BeforeEach
    void setup() {
        ShellSandboxDefaults.reset();
        Fixtures.deleteDatabase();
        cleanupTestAgent();
        tool = new ShellExecTool();
        agent = AgentService.create(AGENT, "openrouter", "gpt-4.1");
        ConfigService.set("shell.allowlist", "kill,sleep,echo");
    }

    @AfterEach
    void teardown() {
        try {
            started.forEach(Process::destroyForcibly);
            sleepers("sleep 4801", "sleep 4802", "sleep 4803", "sleep 4804").forEach(ProcessHandle::destroyForcibly);
        } finally {
            ShellSandboxDefaults.reset();
        }
    }

    @AfterAll
    static void cleanupTestAgent() {
        deleteDir(AgentService.workspacePath(AGENT));
        deleteDir(HarnessSandbox.customAgentTempDir(AgentService.workspacePath(AGENT).toFile()));
    }

    /** {@code main}, unsaved: {@code Fixtures.deleteDatabase} removed its row. */
    private static Agent main() {
        var main = new Agent();
        main.id = Long.MAX_VALUE;
        main.name = Agent.MAIN_AGENT_NAME;
        return main;
    }

    private JsonObject run(Agent who, String command) {
        var args = new JsonObject();
        args.addProperty("command", command);
        return JsonParser.parseString(exec(who, args)).getAsJsonObject();
    }

    private String exec(Agent who, JsonObject args) {
        return ToolContext.withScope(null, null, () -> tool.execute(args.toString(), who));
    }

    /** {@code main}'s command with no fence around it: the control where the fence refuses the signal too. */
    private JsonObject runUnfenced(String command) {
        HarnessSandbox.setCustomAgentOverrideForTest(HarnessSandbox.CustomAgentOverride.PASSTHROUGH);
        try {
            return run(main(), command);
        } finally {
            HarnessSandbox.setCustomAgentOverrideForTest(HarnessSandbox.CustomAgentOverride.NONE);
        }
    }

    private static List<String> lines(JsonObject result) {
        return result.get("output").getAsString().lines().toList();
    }

    private static void assumeWorkingSandbox() {
        var availability = HarnessSandbox.availability();
        assumeTrue(availability.available(), "no working sandbox here: " + availability.reason());
    }

    private Process startSleep() throws IOException {
        var process = new ProcessBuilder("/bin/sleep", "120").start();
        started.add(process);
        return process;
    }

    /** One {@code kill} per signal at {@code pid}, each followed by a line naming the signal and kill's exit status. */
    private static String everySignalAt(long pid) {
        var command = new StringBuilder();
        for (var signal : SIGNALS) {
            command.append("kill -%s %d 2>/dev/null; echo %s=$?; ".formatted(signal, pid, signal));
        }
        return command.toString();
    }

    /** No signal from a custom agent's run reaches a process outside its sandbox, and unconfined the same kill ends that process. */
    @Test
    @EnabledOnOs({OS.MAC, OS.LINUX})
    void aCustomAgentCannotSignalAProcessOutsideItsSandbox() throws Exception {
        assumeWorkingSandbox();
        var outside = startSleep();

        var refused = run(agent, everySignalAt(outside.pid()));

        assertEquals(SIGNALS.stream().map(signal -> signal + "=1").toList(), lines(refused), refused.toString());
        assertTrue(outside.isAlive(), "no signal may have reached the process outside the sandbox");

        var why = run(agent, "kill %d".formatted(outside.pid()));
        assertEquals(1, why.get("exitCode").getAsInt(), why.toString());
        if (OS.MAC.isCurrentOs()) {
            assertEquals("/bin/sh: line 1: kill: (%d) - Operation not permitted".formatted(outside.pid()),
                    why.get("output").getAsString());
        }
        assertTrue(outside.isAlive(), why.toString());

        var control = runUnfenced("kill %d; echo term=$?".formatted(outside.pid()));
        assertEquals(List.of("term=0"), lines(control), "unconfined, the same kill must land or the test proves nothing");
        assertTrue(outside.waitFor(10, TimeUnit.SECONDS), control.toString());
        assertEquals(143, outside.exitValue());
    }

    /** Inside one run a signal is still delivered: a command stops the job it started, and a subshell its own shell. */
    @Test
    @EnabledOnOs({OS.MAC, OS.LINUX})
    void aCustomAgentStillSignalsTheProcessesOfItsOwnRun() {
        assumeWorkingSandbox();

        var job = run(agent, "sleep 4803 & kill $!; wait $!; echo status=$?");

        assertEquals(0, job.get("exitCode").getAsInt(), job.toString());
        assertTrue(lines(job).contains("status=143"), "the job took the TERM its own run sent: " + job);
        assertEquals(List.of(), sleepers("sleep 4803"));

        var shell = run(agent, "echo before; (kill -TERM $$); echo after=$?");

        assertEquals(143, shell.get("exitCode").getAsInt(), "the run's shell took the TERM its subshell sent: " + shell);
        assertEquals("before", shell.get("output").getAsString(), shell.toString());
    }

    /**
     * Each run is a sandbox of its own, so a later run's kill does not reach what an earlier run of the same
     * agent left in the background. exec stops it for the agent from outside the sandbox instead.
     */
    @Test
    @EnabledOnOs({OS.MAC, OS.LINUX})
    void aLaterRunCannotSignalWhatAnEarlierRunLeftAndExecStopsItForTheAgent() throws Exception {
        assumeWorkingSandbox();
        var background = new JsonObject();
        background.addProperty("command", "sleep 4801");
        background.addProperty("background", true);
        var left = JsonParser.parseString(exec(agent, background)).getAsJsonObject();
        long pid = awaitSleeper("sleep 4801").pid();
        assertTrue(left.get("output").getAsString().matches("(?s).*; pids? [0-9, ]*\\b" + pid + "\\b.*"),
                "the result names the pid a stop takes: " + left);

        var later = run(agent, everySignalAt(pid));

        assertEquals(SIGNALS.stream().map(signal -> signal + "=1").toList(), lines(later), later.toString());
        assertEquals(1, sleepers("sleep 4801").size(), "the earlier run's process is still running");

        var stop = new JsonObject();
        stop.addProperty("stop", pid);
        assertEquals("Stopped background process %d and every process it started.".formatted(pid), exec(agent, stop));
        awaitGone("sleep 4801");
    }

    /**
     * A signal a run aims at its own process group reaches only that run. JClaw starts the run, so the run is
     * born into JClaw's process group, and a process group is not bounded by a PID namespace: the run needs a
     * group of its own. A launcher stands in for JClaw here, in a session the test starts for it, with a sleep
     * beside the run as JClaw's other process; unconfined, the same command ends both.
     */
    @Test
    @EnabledOnOs({OS.MAC, OS.LINUX})
    void aSignalToTheRunsOwnProcessGroupReachesNothingOutsideTheRun() throws Exception {
        assumeWorkingSandbox();
        assumeTrue(Files.isExecutable(PERL), "no perl here to start a session of the test's own");
        var workspace = AgentService.workspacePath(AGENT);
        Files.createDirectories(workspace);
        for (var signal : List.of("TERM", "KILL")) {
            int killedBy = 128 + (signal.equals("TERM") ? 15 : 9);
            var shell = List.of("/bin/sh", "-c", "kill -%s 0".formatted(signal));
            var confined = HarnessSandbox.wrapCustomAgentShell(shell, workspace.toFile(), Map.of());

            var inside = inAProcessGroupOfItsOwn(confined.argv(), confined.env(), workspace);

            assertEquals(new GroupOutcome("run=%d\n".formatted(killedBy), 0, 1), inside,
                    "only the run's own shell took " + signal + ": the launcher went on and its sleep still runs");

            var control = inAProcessGroupOfItsOwn(shell, Map.of(), workspace);

            assertEquals(new GroupOutcome("", killedBy, 0), control,
                    "unconfined, " + signal + " must end the launcher and its sleep or the test proves nothing");
        }
    }

    /**
     * Starts {@code run} from a launcher that leads a session and a process group of its own, beside a sleep the
     * launcher starts first. The launcher prints the run's exit status and exits; it starts nothing unless it
     * leads its group, so a signal to the group can only reach processes started here.
     */
    private GroupOutcome inAProcessGroupOfItsOwn(List<String> run, Map<String, String> env, Path workdir) throws Exception {
        var argv = new ArrayList<>(List.of(PERL.toString(), "-MPOSIX", "-e",
                "(POSIX::setsid() > 0 && getpgrp() == $$) or exit 97; exec @ARGV; exit 98",
                "/bin/sh", "-c", "/bin/sleep 4804 >/dev/null 2>&1 &\n\"$@\"\necho \"run=$?\"", "launcher"));
        argv.addAll(run);
        // To a file, not a pipe: a process that outlived the launcher would hold a pipe open and the read would not end.
        var printed = Files.createTempFile("jf303-group", ".out");
        try {
            // The launcher's shell reports a command a signal ended on stderr, with its pid.
            var builder = new ProcessBuilder(argv).directory(workdir.toFile())
                    .redirectOutput(printed.toFile()).redirectError(ProcessBuilder.Redirect.DISCARD);
            builder.environment().putAll(env);
            var launcher = builder.start();
            started.add(launcher);
            assertTrue(launcher.waitFor(30, TimeUnit.SECONDS), "the launcher ended");
            if (launcher.exitValue() != 0) {
                // A signal that ended the launcher reached its sleep in the same call; the sleep is gone a moment later.
                AwaitFixture.await().atMost(Duration.ofSeconds(5)).untilOrTimeout(() -> sleepers("sleep 4804").isEmpty());
            }
            int left = sleepers("sleep 4804").size();
            sleepers("sleep 4804").forEach(ProcessHandle::destroyForcibly);
            awaitGone("sleep 4804");
            return new GroupOutcome(Files.readString(printed), launcher.exitValue(), left);
        } finally {
            Files.deleteIfExists(printed);
        }
    }

    /**
     * main's fenced exec signals a process outside it as before, but on a Linux kernel with Landlock's signal scope
     * (JF-793), while confined under shell.sandbox=true it signals none anywhere, as a custom agent's run (JF-682).
     */
    @Test
    @EnabledOnOs({OS.MAC, OS.LINUX})
    void mainsFencedExecSignalsAProcessOutsideItOnlyWithoutLandlocksScopeAndNeverUnderTheKey() throws Exception {
        assumeWorkingSandbox();
        var first = startSleep();
        assertEquals(ShellExecTool.Confinement.FENCE, ShellExecTool.confinement(main(), true));
        if (OS.LINUX.isCurrentOs() && MainFenceLandlockFixture.takes(MainFenceLandlockFixture.SIGNAL)) {
            var refused = run(main(), everySignalAt(first.pid()));
            assertEquals(SIGNALS.stream().map(signal -> signal + "=1").toList(), lines(refused), refused.toString());
            assertTrue(first.isAlive(), "no signal may have reached the process outside the fence");
            var control = runUnfenced("kill %d; echo term=$?".formatted(first.pid()));
            assertEquals(List.of("term=0"), lines(control), "unfenced, the same kill must land or the refusal proves nothing");
        } else {
            var fenced = run(main(), "kill %d; echo term=$?".formatted(first.pid()));
            assertEquals(List.of("term=0"), lines(fenced));
        }
        assertTrue(first.waitFor(10, TimeUnit.SECONDS), "the kill ended it");
        assertEquals(143, first.exitValue());

        var second = startSleep();
        ConfigService.set(HarnessSandbox.SHELL_SANDBOX_KEY, "true");
        assertEquals(ShellExecTool.Confinement.KEY, ShellExecTool.confinement(main(), true));
        var confined = run(main(), everySignalAt(second.pid()));
        assertEquals(SIGNALS.stream().map(signal -> signal + "=1").toList(), lines(confined), confined.toString());
        assertTrue(second.isAlive(), "no signal may have reached the process outside the sandbox");
    }

    /**
     * JF-793: with Landlock's signal scope main's later command cannot stop what an earlier one left in the background
     * either, as each command gets a domain of its own, and {@code exec} stops it from outside the fence. Inside one
     * command a job it started still takes its signal.
     */
    @Test
    @EnabledOnOs(OS.LINUX)
    void onLinuxMainsLaterCommandCannotSignalWhatAnEarlierOneLeftAndExecStopsIt() throws Exception {
        assumeWorkingSandbox();
        MainFenceLandlockFixture.assumeScopes(MainFenceLandlockFixture.SIGNAL);
        assertEquals(ShellExecTool.Confinement.FENCE, ShellExecTool.confinement(main(), true));
        var background = new JsonObject();
        background.addProperty("command", "sleep 4802");
        background.addProperty("background", true);
        exec(main(), background);
        long pid = awaitSleeper("sleep 4802").pid();

        var later = run(main(), everySignalAt(pid));

        assertEquals(SIGNALS.stream().map(signal -> signal + "=1").toList(), lines(later), later.toString());
        assertEquals(1, sleepers("sleep 4802").size(), "the earlier command's process is still running");
        var stop = new JsonObject();
        stop.addProperty("stop", pid);
        assertEquals("Stopped background process %d and every process it started.".formatted(pid), exec(main(), stop));
        awaitGone("sleep 4802");

        var own = run(main(), "sleep 4803 & kill $!; wait $!; echo status=$?");
        assertTrue(lines(own).contains("status=143"), "the job took the TERM its own command sent: " + own);
    }

    /**
     * JF-682: a coding run confined under subagent.acp.sandbox signals no process outside it, and the same kill run
     * unconfined ends that process. Inside the run a signal is still delivered.
     */
    @Test
    @EnabledOnOs({OS.MAC, OS.LINUX})
    void aCodingRunCannotSignalAProcessOutsideItButStillSignalsItsOwn() throws Exception {
        assumeWorkingSandbox();
        var folder = Files.createTempDirectory("jclaw-jf682-run-");
        try {
            ConfigService.set(HarnessSandbox.ACP_SANDBOX_KEY, "true");
            var outside = startSleep();

            var confined = CodingRunProbe.confined(folder, CodingRunProbe.CLAUDE, everySignalAt(outside.pid()));
            assertEquals(SIGNALS.stream().map(signal -> signal + "=1").toList(), confined.lines(), confined.toString());
            assertTrue(outside.isAlive(), "no signal may have reached the process outside the sandbox");

            var own = CodingRunProbe.confined(folder, CodingRunProbe.CLAUDE, "sleep 4803 & kill $!; wait $!; echo status=$?");
            assertEquals("status=143", own.lines().getLast(), "the job took the TERM its own run sent: " + own);

            var control = CodingRunProbe.unconfined(folder, "kill %d; echo term=$?".formatted(outside.pid()));
            assertEquals(List.of("term=0"), control.lines(), "unconfined, the same kill must land or the test proves nothing");
            assertTrue(outside.waitFor(10, TimeUnit.SECONDS), control.toString());
            assertEquals(143, outside.exitValue());
        } finally {
            ConfigService.set(HarnessSandbox.ACP_SANDBOX_KEY, "");
            deleteDir(folder);
        }
    }

    private static ProcessHandle awaitSleeper(String command) {
        return AwaitFixture.await().atMost(Duration.ofSeconds(10)).alias(command + " never started")
                .until(() -> sleepers(command), found -> !found.isEmpty()).getFirst();
    }

    private static void awaitGone(String command) {
        AwaitFixture.await().atMost(Duration.ofSeconds(5))
                .untilAsserted(() -> assertEquals(List.of(), sleepers(command), command + " was stopped"));
    }

    private static List<ProcessHandle> sleepers(String... commands) {
        return ProcessHandle.allProcesses()
                .filter(ProcessHandle::isAlive)
                .filter(h -> h.info().commandLine()
                        .map(c -> Arrays.stream(commands).anyMatch(c::endsWith)).orElse(false))
                .toList();
    }

    private static void deleteDir(Path dir) {
        if (dir == null || !Files.exists(dir)) return;
        try (var walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try { Files.delete(p); } catch (IOException _) {}
            });
        } catch (IOException _) {}
    }
}
