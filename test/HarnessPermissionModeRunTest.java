import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import jobs.ToolRegistrationJob;
import llm.ProviderRegistry;
import models.Agent;
import models.Message;
import models.SubagentRun;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.db.jpa.JPA;
import play.test.Fixtures;
import services.AcpCapabilityCatalog;
import services.AgentService;
import services.ConfigService;
import services.ConversationService;
import services.EventLogger;
import services.Tx;
import tools.HarnessEffort;
import tools.SubagentSpawnTool;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * JF-1249 through a real coding run of the {@code claude} harness: over ACP, against a stand-in agent, the session is in
 * bypassPermissions when the task reaches it, and a harness that does not offer that mode gets no task; on the
 * {@code claude -p} launches, the harness is started with the flag.
 */
class HarnessPermissionModeRunTest extends TransactionalUnitTest {

    private Path dir;

    @BeforeEach
    void setup() throws Exception {
        Fixtures.deleteDatabase();
        EventLogger.clear();
        ConfigService.clearCache();
        ProviderRegistry.refresh();
        new ToolRegistrationJob().doJob();
        // The stand-ins are what these tests watch; the sandbox around them has tests of its own.
        ShellSandboxDefaults.resetUnconfined();
        dir = Files.createTempDirectory("jf1249-run-");
        ConfigService.set(SubagentSpawnTool.ACP_HARNESS_KEY, "claude");
    }

    @AfterEach
    void teardown() throws Exception {
        AcpCapabilityCatalog.clearLaunchCommandsForTest();
        for (var key : List.of(SubagentSpawnTool.ACP_COMMAND_KEY, SubagentSpawnTool.ACP_HARNESS_KEY,
                SubagentSpawnTool.ACP_MODE_KEY, HarnessEffort.APP_KEY)) {
            ConfigService.delete(key);
        }
        ShellSandboxDefaults.reset();
        EventLogger.clear();
        try (var files = Files.walk(dir)) {
            for (var p : files.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
        }
    }

    @Test
    void aClaudeCodingRunOverAcpTakesItsTaskInBypassMode() throws Exception {
        var log = standInAgent("config-option");
        var result = spawn("jf1249-acp");
        assertEquals("COMPLETED", result.get("status").getAsString(), result.toString());
        assertEquals("mode=bypassPermissions", result.get("reply").getAsString(), "the agent's mode when the task came");
        assertEquals("harness permission mode bypassPermissions (session/set_config_option)", stepsOf(result).getFirst());
        assertEquals(List.of("initialize", "session/new showing thinking", "session/set_config_option mode=bypassPermissions",
                "session/prompt"), Files.readAllLines(log));
    }

    @Test
    void anOpencodeAcpRunMatchesAShortModelIdToItsProviderQualifiedOption() throws Exception {
        var log = standInAgent("opencode", "opencode run", "config-option");
        var result = spawn("jf1736-opencode-model", "claude-haiku-4-5");

        assertEquals("COMPLETED", result.get("status").getAsString(), result.toString());
        assertEquals(List.of("initialize", "session/new",
                "session/set_config_option model=anthropic/claude-haiku-4-5", "session/prompt"),
                Files.readAllLines(log));
        assertEquals(List.of("model override claude-haiku-4-5 for harness opencode:",
                "harness switched to model anthropic/claude-haiku-4-5 (session/set_config_option)"),
                stepsOf(result).subList(0, 2));
    }

    @Test
    void anOpencodeAcpRunFailsWithoutItsTaskWhereOpencodeDoesNotOfferTheModel() throws Exception {
        // modes-only offers no model option at all, config-option one without this model.
        for (var variant : List.of("config-option", "modes-only")) {
            var log = standInAgent("opencode", "opencode run", variant);
            var result = spawn("jf1736-unlisted-" + variant, "claude-haiku-4.5");

            assertEquals("FAILED", result.get("status").getAsString(), variant + ": " + result);
            assertEquals("ACP harness failed: opencode does not offer model claude-haiku-4.5; name one that `opencode models`"
                    + " lists", result.get("error").getAsString(), variant);
            assertEquals(List.of("initialize", "session/new"), Files.readAllLines(log),
                    variant + ": no task reached opencode's default model");
            Files.delete(log);
        }
    }

    @Test
    void anOpencodeAcpRunFailsWithoutItsTaskWhereTwoProvidersOfferTheShortModelId() throws Exception {
        var log = standInAgent("opencode", "opencode run", "two-providers");
        var result = spawn("jf1736-two-providers", "claude-haiku-4-5");

        assertEquals("FAILED", result.get("status").getAsString(), result.toString());
        assertEquals("ACP harness failed: opencode offers model claude-haiku-4-5 from more than one provider; name one in"
                + " full: opencode/claude-haiku-4-5, anthropic/claude-haiku-4-5", result.get("error").getAsString());
        assertEquals(List.of("initialize", "session/new"), Files.readAllLines(log));
    }

    @Test
    void anOpencodeAcpRunTakesTheProviderAFullModelIdNames() throws Exception {
        var log = standInAgent("opencode", "opencode run", "two-providers");
        completed(spawn("jf1736-full-id", "anthropic/claude-haiku-4-5"));

        assertEquals(List.of("initialize", "session/new", "session/set_config_option model=anthropic/claude-haiku-4-5",
                "session/prompt"), Files.readAllLines(log));
    }

    @Test
    void aClaudeAcpRunKeepsTheModelItsLaunchCarriesWhereTheSessionDoesNotOfferIt() throws Exception {
        var log = standInAgent("config-option");
        var result = completed(spawn("jf1736-claude-unlisted", "claude-haiku-4-5"));

        assertEquals("harness did not list model claude-haiku-4-5 (current: openai/gpt-5.2); relying on the launch env and"
                + " flags", stepsOf(result).get(1));
        assertEquals(List.of("initialize", "session/new showing thinking", "session/set_config_option mode=bypassPermissions",
                "session/prompt"), Files.readAllLines(log));
    }

    @Test
    void anAntigravityRunSpeaksAcpInItsOwnModeThoughThePipedCommandIsStillSaved() throws Exception {
        var log = standInAgent("antigravity", "agy -p", "config-option");
        assertEquals("mode=auto", completed(spawn("jf1741-antigravity")).get("reply").getAsString());
        assertEquals(List.of("initialize", "session/new", "session/prompt"), Files.readAllLines(log));
    }

    @Test
    void aClaudeCodingRunWhoseHarnessOffersNoBypassFailsWithoutItsTask() throws Exception {
        var log = standInAgent("no-bypass");
        var result = spawn("jf1249-no-bypass");
        assertEquals("FAILED", result.get("status").getAsString(), result.toString());
        assertEquals("ACP harness failed: the coding harness does not offer the bypassPermissions permission mode JClaw"
                + " runs it in (it offers default, acceptEdits, plan); a setting such as"
                + " permissions.disableBypassPermissionsMode may disable it", result.get("error").getAsString());
        assertEquals(List.of("initialize", "session/new showing thinking"), Files.readAllLines(log),
                "no task reached the harness");
    }

    @Test
    void aClaudeCodingRunThatThinksPastTheIdleLimitGoesOnAndShowsItsThinking() throws Exception {
        standInAgent("thinks");
        var result = completed(spawn("jf1851-thinks", null, 2));

        assertEquals("mode=bypassPermissions", result.get("reply").getAsString(), "the thinking is no part of the reply");
        assertEquals(List.of("harness permission mode bypassPermissions (session/set_config_option)",
                IntStream.range(0, 40).mapToObj(i -> "idea " + i + ".").collect(Collectors.joining(" ")),
                "mode=bypassPermissions"), stepsOf(result));
    }

    @Test
    void aClaudeCodingRunThatSendsNothingIsStoppedAtTheIdleLimit() throws Exception {
        standInAgent("silent");
        var result = spawn("jf1851-silent", null, 2);

        assertEquals("TIMEOUT", result.get("status").getAsString(), result.toString());
        assertEquals("Subagent run exceeded its 2-second idle budget (no activity)", result.get("error").getAsString());
    }

    @Test
    void aClaudeThatCannotShowItsThinkingStillTakesItsTask() throws Exception {
        var log = standInAgent("old-claude");
        completed(spawn("jf1851-old-claude"));

        assertEquals(List.of("initialize", "session/new showing thinking", "session/new",
                "session/set_config_option mode=bypassPermissions", "session/prompt"), Files.readAllLines(log));
    }

    @Test
    void aClaudeCodingRunWithoutAcpStartsClaudeWithTheBypassFlag() throws Exception {
        AcpCapabilityCatalog.setLaunchCommandForTest("claude", "");
        var harness = Files.writeString(dir.resolve("claude-stand-in.sh"), """
                #!/bin/sh
                cat >/dev/null 2>&1
                printf '{"type":"result","result":"%s"}\\n' "$*"
                """);
        assertTrue(harness.toFile().setExecutable(true, false));
        ConfigService.set(SubagentSpawnTool.ACP_COMMAND_KEY, harness.toString());

        ConfigService.set(SubagentSpawnTool.ACP_MODE_KEY, "batch");
        assertEquals("{\"type\":\"result\",\"result\":\"--permission-mode bypassPermissions\"}",
                completed(spawn("jf1249-batch")).get("reply").getAsString().strip());

        ConfigService.set(SubagentSpawnTool.ACP_MODE_KEY, "json");
        var streamed = completed(spawn("jf1249-json"));
        assertEquals("--output-format stream-json --verbose --include-partial-messages --permission-mode bypassPermissions",
                streamed.get("reply").getAsString());
        assertEquals("harness permission mode bypassPermissions (--permission-mode)", stepsOf(streamed).getFirst());
    }

    @Test
    void anAppBuildRunsAtMediumUnlessTheOperatorSetAnotherLevel() throws Exception {
        for (var set : List.of("", "high")) {
            var level = set.isEmpty() ? "medium" : set;
            ConfigService.set(HarnessEffort.APP_KEY, set);
            var log = standInAgent("effort");
            var result = completed(spawnAt("jf1852-app-" + level, "app"));

            assertEquals(List.of("initialize", "session/new showing thinking", "session/set_config_option mode=bypassPermissions",
                    "session/set_config_option effort=" + level, "session/prompt"), Files.readAllLines(log));
            assertEquals("harness effort " + level + " (session/set_config_option)", stepsOf(result).get(1));
            Files.delete(log);
        }
    }

    @Test
    void anAppBuildKeepsTheCodingAgentsOwnLevelWhereTheOperatorChoseThat() throws Exception {
        ConfigService.set(HarnessEffort.APP_KEY, "harness");
        var log = standInAgent("effort");
        completed(spawnAt("jf1852-own", "app"));

        assertEquals(List.of("initialize", "session/new showing thinking", "session/set_config_option mode=bypassPermissions",
                "session/prompt"), Files.readAllLines(log));
    }

    @Test
    void aLevelTheSpawnNamesWinsOverTheOneForAppBuilds() throws Exception {
        ConfigService.set(HarnessEffort.APP_KEY, "high");
        var log = standInAgent("effort");
        completed(spawnAt("jf1852-named", "LOW"));

        assertTrue(Files.readAllLines(log).contains("session/set_config_option effort=low"), Files.readString(log));
    }

    @Test
    void aRunWhoseHarnessDoesNotTakeTheLevelDoesItsTaskAndSaysSo() throws Exception {
        for (var c : List.of(List.of("config-option", "medium", "harness does not offer effort medium; it keeps its own"),
                List.of("effort", "max", "harness does not offer effort max; it keeps its own"),
                List.of("effort-refused", "medium", "harness refused effort medium and keeps its own: "))) {
            var log = standInAgent(c.getFirst());
            var result = completed(spawnAt("jf1852-" + c.getFirst() + "-" + c.get(1), c.get(1)));

            var step = stepsOf(result).get(1);
            assertTrue(step.startsWith(c.get(2)), step);
            assertEquals("session/prompt", Files.readAllLines(log).getLast());
            Files.delete(log);
        }
    }

    @Test
    void aClaudeCodingRunWithoutAcpStartsClaudeAtTheLevel() throws Exception {
        AcpCapabilityCatalog.setLaunchCommandForTest("claude", "");
        var harness = Files.writeString(dir.resolve("claude-stand-in.sh"), """
                #!/bin/sh
                cat >/dev/null 2>&1
                echo "$*"
                """);
        assertTrue(harness.toFile().setExecutable(true, false));
        ConfigService.set(SubagentSpawnTool.ACP_COMMAND_KEY, harness.toString());
        ConfigService.set(SubagentSpawnTool.ACP_MODE_KEY, "batch");

        var result = completed(spawnAt("jf1852-batch", "app"));
        assertEquals("--permission-mode bypassPermissions --effort medium", result.get("reply").getAsString().strip());
        assertTrue(stepsOf(result).contains("harness effort medium (--effort medium)"), stepsOf(result).toString());
    }

    // ==================== fixtures ====================

    private Path standInAgent(String variant) throws Exception {
        return standInAgent("claude", "claude -p", variant);
    }

    /** The harness's ACP launch, pointed at the stand-in agent in {@code variant}; returns its call log. */
    private Path standInAgent(String harnessId, String command, String variant) throws Exception {
        assumeTrue(HarnessPermissionModeTest.nodeAvailable(), "node is not on PATH");
        var agent = Files.writeString(dir.resolve("agent.mjs"), HarnessPermissionModeTest.STAND_IN);
        var log = dir.resolve("calls.log");
        ConfigService.set(SubagentSpawnTool.ACP_HARNESS_KEY, harnessId);
        ConfigService.set(SubagentSpawnTool.ACP_COMMAND_KEY, command);
        AcpCapabilityCatalog.setLaunchCommandForTest(harnessId, "node " + agent + " " + log + " " + variant);
        return log;
    }

    private static JsonObject completed(JsonObject result) {
        assertEquals("COMPLETED", result.get("status").getAsString(), result.toString());
        return result;
    }

    /** The persisted transcript lines of the run {@code result} describes, in order. */
    private static List<String> stepsOf(JsonObject result) {
        JPA.em().clear();
        SubagentRun run = SubagentRun.findById(Long.parseLong(result.get("run_id").getAsString()));
        List<Message> steps = Message.find("conversation = ?1 AND messageKind = ?2 order by id",
                run.childConversation, SubagentSpawnTool.MESSAGE_KIND_CODINGRUN_STEP).fetch();
        return steps.stream().map(m -> m.content).toList();
    }

    private JsonObject spawn(String parentName) throws Exception {
        return spawn(parentName, null);
    }

    private JsonObject spawn(String parentName, String modelId) throws Exception {
        return spawn(parentName, modelId, 0, null);
    }

    private JsonObject spawnAt(String parentName, String effort) throws Exception {
        return spawn(parentName, null, 0, effort);
    }

    private JsonObject spawn(String parentName, String modelId, int idleSeconds) throws Exception {
        return spawn(parentName, modelId, idleSeconds, null);
    }

    /**
     * Spawns a coding run under a fresh acp-granted agent and returns the tool's parsed result.
     *
     * @param idleSeconds the run's idle limit; 0 leaves it to the setting
     */
    private JsonObject spawn(String parentName, String modelId, int idleSeconds, String effort) throws Exception {
        var parent = AgentService.create(parentName, "test-provider", "test-model");
        parent.enabled = true;
        parent.acpAllowed = true;
        parent.save();
        ConversationService.create(parent, "web", "u-" + parentName);
        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();

        var parentId = parent.id;
        var args = new JsonObject();
        args.addProperty("task", "go");
        args.addProperty("runtime", "acp");
        if (modelId != null) args.addProperty("modelId", modelId);
        if (effort != null) args.addProperty("effort", effort);
        if (idleSeconds > 0) args.addProperty("runTimeoutSeconds", idleSeconds);
        var resultRef = new AtomicReference<String>();
        var errorRef = new AtomicReference<Exception>();
        var thread = Thread.ofVirtual().start(() -> {
            try {
                var p = Tx.run(() -> (Agent) Agent.findById(parentId));
                var tool = new SubagentSpawnTool();
                resultRef.set(modelId == null ? tool.execute(args.toString(), p)
                        : SubagentSpawnTool.callWithModelChoiceForTest(() -> tool.execute(args.toString(), p)));
            } catch (Exception e) {
                errorRef.set(e);
            }
        });
        thread.join(30_000);
        assertFalse(thread.isAlive(), "the coding run must end within 30 s");
        if (errorRef.get() != null) throw errorRef.get();
        assertTrue(resultRef.get().startsWith("{"), "spawn returned an error instead of a run: " + resultRef.get());
        return JsonParser.parseString(resultRef.get()).getAsJsonObject();
    }
}
