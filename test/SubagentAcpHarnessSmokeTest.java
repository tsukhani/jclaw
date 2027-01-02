import com.google.gson.JsonParser;
import jobs.ToolRegistrationJob;
import llm.ProviderRegistry;
import models.Agent;
import models.SubagentRun;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import play.db.jpa.JPA;
import play.test.Fixtures;
import services.AcpCapabilityCatalog;
import services.AgentService;
import services.ConfigService;
import services.ConversationService;
import services.EventLogger;
import services.SubagentRegistry;
import services.Tx;
import tools.SubagentSpawnTool;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * JCLAW-658 smoke test: the {@code runtime:"acp"} external-harness path end to
 * end. Tier 1 (Pi / Claude Code / Codex CLI) already ships via the existing acp
 * runtime; this exercises the operator-facing enablement flow — configure
 * {@link SubagentSpawnTool#ACP_COMMAND_KEY}, grant the agent {@code acpAllowed},
 * spawn with {@code runtime:"acp"} — against a real on-disk fake harness and
 * asserts a persisted {@code COMPLETED} {@link SubagentRun}.
 *
 * <p>The harness stand-in is a tiny POSIX shell script that copies its stdin
 * (the delivered task) to stdout behind a fixed marker, so the assertion proves
 * both directions of the seam: the task reaches the process on stdin, and the
 * process's stdout is captured back as the child reply. It is a genuine external
 * subprocess (distinct from {@code SubagentSpawnToolTest}'s {@code cat} unit
 * case, which asserts only the returned JSON) — the crux here is the DB row.
 */
class SubagentAcpHarnessSmokeTest extends TransactionalUnitTest {

    private static final String MARKER = "HARNESS_SAW:";
    /** What {@link #KEEPS_STARTING} starts, told by its length from what any other test JVM starts. */
    private static final String SECONDS = "4794." + ProcessHandle.current().pid();
    /**
     * Speaks ACP, starts a program every 5 ms once it has its task, and ends when its input does. Its 1,000 last past
     * the idle limit below; with no end to them, a stop that hung took every file handle of the build host (JF-1769).
     */
    private static final String KEEPS_STARTING = """
            import { spawn } from 'node:child_process'
            import readline from 'node:readline'
            const answers = { initialize: { protocolVersion: 1, agentCapabilities: {}, authMethods: [] },
              'session/new': { sessionId: 's1' } }
            let left = 1000
            const start = () => { if (left-- > 0) spawn('sleep', [process.argv[2]], { stdio: 'ignore' }) }
            readline.createInterface({ input: process.stdin }).on('line', line => {
              const { id, method } = JSON.parse(line)
              if (answers[method]) process.stdout.write(JSON.stringify({ jsonrpc: '2.0', id, result: answers[method] }) + '\\n')
              if (method === 'session/prompt') setInterval(start, 5)
            }).on('close', () => process.exit())
            """;
    private static final String CUT_NOTE =
            "\n\n[Output truncated: the harness printed more than 400,000 bytes, and only the first 400,000 are kept.]";
    private static final Pattern REPEATED = Pattern.compile("(.)\\1{99,}+");
    private Path harness;

    @BeforeEach
    void setup() throws Exception {
        Fixtures.deleteDatabase();
        EventLogger.clear();
        ConfigService.clearCache();
        ProviderRegistry.refresh();
        new ToolRegistrationJob().doJob();

        // Fake harness: emit a fixed marker, then echo stdin (the task) through.
        harness = Files.createTempFile("jclaw-acp-harness-", ".sh");
        Files.writeString(harness, "#!/bin/sh\nprintf '" + MARKER + "'\ncat\n");
        harness.toFile().setExecutable(true, false);
    }

    @AfterEach
    void teardown() throws Exception {
        // The harness first: one that a failed stop left running goes on starting programs.
        running(harness.toString()).forEach(ProcessHandle::destroyForcibly);
        running(SECONDS).forEach(ProcessHandle::destroyForcibly);
        AcpCapabilityCatalog.clearLaunchCommandsForTest();
        ConfigService.delete(SubagentSpawnTool.ACP_HARNESS_KEY);
        ShellSandboxDefaults.reset();
        EventLogger.clear();
        if (harness != null) Files.deleteIfExists(harness);
    }

    @Test
    void acpHarnessSpawnPersistsCompletedRun() throws Exception {
        // Operator setup: point the acp runtime at the harness and grant the
        // capability to this (non-main) agent.
        ConfigService.set(SubagentSpawnTool.ACP_COMMAND_KEY, harness.toString());
        var parent = createAgent("p-acp-smoke");
        parent.acpAllowed = true;
        parent.save();
        ConversationService.create(parent, "web", "u-acp-smoke");
        commitAndReopen();

        var reply = invokeOnVirtualThread(parent.id,
                "{\"task\":\"smoke-check\",\"runtime\":\"acp\"}");
        var json = JsonParser.parseString(reply).getAsJsonObject();

        assertEquals("COMPLETED", json.get("status").getAsString(),
                "runtime=acp against a working harness must report COMPLETED");
        assertEquals(MARKER + "smoke-check", json.get("reply").getAsString(),
                "the harness stdout (marker + task-from-stdin) must be the child reply");

        // The crux: a terminal SubagentRun is persisted COMPLETED with the
        // harness output as its outcome.
        long runId = Long.parseLong(json.get("run_id").getAsString());
        JPA.em().clear();
        SubagentRun run = SubagentRun.findById(runId);
        assertNotNull(run, "the acp spawn must persist a SubagentRun row");
        assertEquals(SubagentRun.Status.COMPLETED, run.status,
                "the persisted acp run must be COMPLETED");
        assertEquals(MARKER + "smoke-check", run.outcome,
                "COMPLETED acp run's outcome is the harness reply");
    }

    /** Batch mode reads nothing until the program ends, so only its running can show that it works. */
    @Test
    void aBatchRunThatWorksLongerThanItsIdleLimitCompletes() throws Exception {
        var run = runHarness("p-acp-slow", "sleep 2.5\ncat\n", 30);

        assertEquals(SubagentRun.Status.COMPLETED, run.status, run.outcome);
        assertEquals("smoke-check", run.outcome);
    }

    @Test
    void aBatchRunThatHangsIsStoppedAtTheTotalLimit() throws Exception {
        var run = runHarness("p-acp-hung", "exec sleep 60\n", 3);

        assertNotEquals(SubagentRun.Status.COMPLETED, run.status);
        assertTrue(run.outcome.contains("3-second ceiling") || run.outcome.contains("3s ceiling"), run.outcome);
    }

    /** {@code set -e} ends the script once a write fails, as a real coding program ends; a plain script runs on. */
    @Test
    void aHarnessThatWritesPastTheStderrCapCompletes() throws Exception {
        var run = runHarness("p-acp-stderr", "set -e\n" + prints(1_000_000, 'e') + " >&2\nprintf '" + MARKER + "'\ncat\n", 30);

        assertEquals("COMPLETED: " + MARKER + "smoke-check", outcome(run));
    }

    @Test
    void aHarnessThatFailsPastTheStderrCapKeepsItsOwnExitCodeAndTheStartOfItsReason() throws Exception {
        var run = runHarness("p-acp-stderr-fails", "cat > /dev/null\nset -e\n" + prints(1_000_000, 'e') + " >&2\nexit 3\n", 30);

        assertEquals("FAILED: ACP harness exited 3: e*400000" + CUT_NOTE, outcome(run));
    }

    @ParameterizedTest
    @CsvSource({"400000, false", "400001, true", "1000000, true"})
    void aBatchReplyIsCutAtTheOutputCapAndSaysSo(int bytes, boolean cut) throws Exception {
        var run = runHarness("p-acp-stdout", "cat > /dev/null\nset -e\n" + prints(bytes, 'o') + "\n", 30);

        assertEquals("COMPLETED: o*400000" + (cut ? CUT_NOTE : ""), outcome(run));
    }

    /** The program it leaves running holds the run's output open, so that has no end to wait for. */
    @Test
    void aBatchRunPastTheOutputCapDoesNotWaitForAProgramItLeftRunning() throws Exception {
        var run = runHarness("p-acp-left-running",
                "cat > /dev/null\nsleep " + SECONDS + " &\nset -e\n" + prints(1_000_000, 'o') + "\n", 30);

        assertEquals("COMPLETED: o*400000" + CUT_NOTE, outcome(run));
    }

    /** A shell command that prints {@code c} {@code bytes} times. */
    private static String prints(int bytes, char c) {
        return "head -c " + bytes + " /dev/zero | tr '\\0' " + c;
    }

    /** The run's status and outcome, a character repeated 100 times or more given as its count. */
    private static String outcome(SubagentRun run) {
        return run.status + ": " + REPEATED.matcher(run.outcome).replaceAll(m -> m.group(1) + "*" + m.group().length());
    }

    @Test
    void stoppingAnAcpRunLeavesNoneOfTheProgramsItWasStarting() throws Exception {
        var run = startingPrograms("p-acp-stopped", "{\"task\":\"go\",\"runtime\":\"acp\"}");

        var running = Tx.run(() -> ((SubagentRun) SubagentRun.find("status", SubagentRun.Status.RUNNING).first()).id);
        assertTrue(SubagentRegistry.kill(running, "stopped by the test").killed());

        assertNoProgramLeft();
        var ended = run.get(30, TimeUnit.SECONDS);
        assertEquals(SubagentRun.Status.KILLED, ended.status);
        assertEquals("stopped by the test", ended.outcome);
    }

    @Test
    void anAcpRunStoppedAtItsIdleLimitLeavesNoneOfTheProgramsItWasStarting() throws Exception {
        var run = startingPrograms("p-acp-idle", "{\"task\":\"go\",\"runtime\":\"acp\",\"runTimeoutSeconds\":3}");

        var ended = run.get(30, TimeUnit.SECONDS);
        assertEquals(SubagentRun.Status.TIMEOUT, ended.status, ended.outcome);
        assertNoProgramLeft();
    }

    /** Starts a coding run that goes over ACP to {@link #KEEPS_STARTING}, and returns once its programs are running. */
    private CompletableFuture<SubagentRun> startingPrograms(String name, String argsJson) throws Exception {
        assumeTrue(HarnessPermissionModeTest.nodeAvailable(), "node is not on PATH");
        // The stand-in is what these tests watch; the sandbox around it has tests of its own.
        ShellSandboxDefaults.resetUnconfined();
        Files.delete(harness);
        harness = Files.writeString(Files.createTempFile("jclaw-acp-harness-", ".mjs"), KEEPS_STARTING);
        ConfigService.set(SubagentSpawnTool.ACP_HARNESS_KEY, "antigravity");
        ConfigService.set(SubagentSpawnTool.ACP_COMMAND_KEY, "agy -p");
        AcpCapabilityCatalog.setLaunchCommandForTest("antigravity", "node " + harness + " " + SECONDS);
        var parent = createAgent(name);
        parent.acpAllowed = true;
        parent.save();
        ConversationService.create(parent, "web", "u-" + name);
        commitAndReopen();
        var parentId = parent.id;
        var run = CompletableFuture.supplyAsync(() -> spawnedRun(parentId, argsJson));
        AwaitFixture.await().untilAsserted(() -> assertTrue(running(SECONDS).size() > 5, "the run starts programs"));
        return run;
    }

    private SubagentRun spawnedRun(Long parentAgentId, String argsJson) {
        try {
            var reply = JsonParser.parseString(invokeOnVirtualThread(parentAgentId, argsJson)).getAsJsonObject();
            var runId = Long.parseLong(reply.get("run_id").getAsString());
            return Tx.run(() -> (SubagentRun) SubagentRun.findById(runId));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** Waits, since a killed program is still listed until its new parent has collected it; one that was missed sleeps on. */
    private static void assertNoProgramLeft() {
        AwaitFixture.await().untilAsserted(() -> assertEquals(List.of(), running(SECONDS), "programs still running"));
    }

    private static List<ProcessHandle> running(String argument) {
        return ProcessHandle.allProcesses()
                .filter(p -> p.info().arguments().filter(a -> List.of(a).contains(argument)).isPresent())
                .toList();
    }

    /** Runs a batch harness of {@code body} with a one-second idle limit and the given total limit. */
    private SubagentRun runHarness(String agentName, String body, int totalLimitSeconds) throws Exception {
        Files.writeString(harness, "#!/bin/sh\n" + body);
        ConfigService.set(SubagentSpawnTool.ACP_COMMAND_KEY, harness.toString());
        ConfigService.set(SubagentSpawnTool.MAX_WALLCLOCK_KEY, String.valueOf(totalLimitSeconds));
        var parent = createAgent(agentName);
        parent.acpAllowed = true;
        parent.save();
        ConversationService.create(parent, "web", "u-" + agentName);
        commitAndReopen();

        var reply = invokeOnVirtualThread(parent.id,
                "{\"task\":\"smoke-check\",\"runtime\":\"acp\",\"runTimeoutSeconds\":1}");

        JPA.em().clear();
        return SubagentRun.findById(Long.parseLong(
                JsonParser.parseString(reply).getAsJsonObject().get("run_id").getAsString()));
    }

    private Agent createAgent(String name) {
        var agent = AgentService.create(name, "test-provider", "test-model");
        agent.enabled = true;
        agent.save();
        return agent;
    }

    /** Commit pending setup rows so the VT-dispatched child run sees them. */
    private static void commitAndReopen() {
        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();
    }

    /** Drive SubagentSpawnTool.execute on a VT so its child run observes
     *  committed rows through its own persistence context. */
    private String invokeOnVirtualThread(Long parentAgentId, String argsJson) throws Exception {
        var resultRef = new AtomicReference<String>();
        var errorRef = new AtomicReference<Exception>();
        var thread = Thread.ofVirtual().start(() -> {
            try {
                var parent = Tx.run(() -> (Agent) Agent.findById(parentAgentId));
                var tool = new SubagentSpawnTool();
                resultRef.set(tool.execute(argsJson, parent));
            } catch (Exception e) {
                errorRef.set(e);
            }
        });
        thread.join(30_000);
        assertFalse(thread.isAlive(), "acp spawn must complete within 30s");
        if (errorRef.get() != null) throw errorRef.get();
        return resultRef.get();
    }
}
