import com.google.gson.JsonParser;
import jobs.ToolRegistrationJob;
import llm.ProviderRegistry;
import models.Agent;
import models.Message;
import models.SubagentRun;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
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
import tools.SubagentSpawnTool;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

/**
 * JCLAW-659: the config-key checks of the {@code runtime:"acp"} external-harness path. A misconfigured
 * harness id ({@link SubagentSpawnTool#ACP_HARNESS_KEY}) or mode ({@link SubagentSpawnTool#ACP_MODE_KEY})
 * must be rejected up front with a key-naming error, without spawning a run. {@code acpRuntimeError} checks
 * before any DB work, so the returned error string is itself proof no {@link SubagentRun}, child Agent or
 * child Conversation was written. The package-private validator isn't reachable from the default package,
 * so the checks go through {@link SubagentSpawnTool#execute}.
 *
 * <p>The harness stand-in echoes a marker then the task, so a completed batch run's outcome is
 * {@code MARKER + task}.
 */
class AcpHarnessConfigValidationTest extends TransactionalUnitTest {

    private static final String MARKER = "HARNESS_SAW:";
    private Path harness;

    @BeforeEach
    void setup() throws Exception {
        Fixtures.deleteDatabase();
        EventLogger.clear();
        ConfigService.clearCache();
        ProviderRegistry.refresh();
        new ToolRegistrationJob().doJob();

        // Fake harness: emit a fixed marker, then echo stdin (the task) through.
        harness = Files.createTempFile("jclaw-acp-cfg-harness-", ".sh");
        Files.writeString(harness, "#!/bin/sh\nprintf '" + MARKER + "'\ncat\n");
        harness.toFile().setExecutable(true, false);
    }

    @AfterEach
    void teardown() throws Exception {
        AcpCapabilityCatalog.clearLaunchCommandsForTest();
        EventLogger.clear();
        if (harness != null) Files.deleteIfExists(harness);
    }

    @Test
    void rejectsUnknownHarness() throws Exception {
        // A working command (so the harness-command gate passes) but a bogus
        // harness id — validation must stop here, before the mode check.
        ConfigService.set(SubagentSpawnTool.ACP_COMMAND_KEY, harness.toString());
        ConfigService.set(SubagentSpawnTool.ACP_HARNESS_KEY, "nope");
        var parent = grantedAgent("p-acp-bad-harness");
        commitAndReopen();

        var reply = invokeOnVirtualThread(parent.id,
                "{\"task\":\"reject-check\",\"runtime\":\"acp\"}");

        // acpRuntimeError returns a plain-text error before any DB work — a
        // returned error string (not a JSON status object) is proof no run,
        // child Agent, or child Conversation was written.
        assertTrue(reply.startsWith("Error:"),
                "an unknown harness id must yield a plain-text error, not a spawned run: " + reply);
        assertTrue(reply.contains(SubagentSpawnTool.ACP_HARNESS_KEY),
                "the error must name the misconfigured key subagent.acp.harness: " + reply);
        assertTrue(reply.contains("pi") && reply.contains("claude")
                        && reply.contains("codex") && reply.contains("gemini")
                        && reply.contains("opencode") && reply.contains("antigravity")
                        && reply.contains("generic"),
                "the error must enumerate the allowed harness ids: " + reply);
    }

    @Test
    void rejectsUnknownMode() throws Exception {
        // Harness id left unset (defaults to generic, so the harness gate passes)
        // and a bogus mode — validation must reject on the mode check.
        ConfigService.set(SubagentSpawnTool.ACP_COMMAND_KEY, harness.toString());
        ConfigService.set(SubagentSpawnTool.ACP_MODE_KEY, "nope");
        var parent = grantedAgent("p-acp-bad-mode");
        commitAndReopen();

        var reply = invokeOnVirtualThread(parent.id,
                "{\"task\":\"reject-check\",\"runtime\":\"acp\"}");

        assertTrue(reply.startsWith("Error:"),
                "an unknown mode must yield a plain-text error, not a spawned run: " + reply);
        assertTrue(reply.contains(SubagentSpawnTool.ACP_MODE_KEY),
                "the error must name the misconfigured key subagent.acp.mode: " + reply);
        assertTrue(reply.contains("batch") && reply.contains("json") && reply.contains("rpc"),
                "the error must enumerate the allowed modes: " + reply);
    }

    @Test
    void rejectsAnEffortThatIsNoLevelOrNotForACodingRun() throws Exception {
        ConfigService.set(SubagentSpawnTool.ACP_COMMAND_KEY, harness.toString());
        var parent = grantedAgent("p-acp-bad-effort");
        commitAndReopen();

        assertEquals("Error: 'effort' must be low, medium, high, xhigh, max or app, the level set for app builds.",
                invokeOnVirtualThread(parent.id, "{\"task\":\"x\",\"runtime\":\"acp\",\"effort\":\"extreme\"}"));
        assertEquals("Error: 'effort' sets how hard a coding run thinks, so it needs runtime=\"acp\".",
                invokeOnVirtualThread(parent.id, "{\"task\":\"x\",\"effort\":\"low\"}"));
    }

    @Test
    void batchModeDefaultUnchanged() throws Exception {
        // No mode configured => default batch: a well-formed acp spawn must
        // COMPLETE via the one-shot capture path, unchanged by the new validation.
        ConfigService.set(SubagentSpawnTool.ACP_COMMAND_KEY, harness.toString());
        var parent = grantedAgent("p-acp-default-batch");
        ConversationService.create(parent, "web", "u-acp-default-batch");
        commitAndReopen();

        var reply = invokeOnVirtualThread(parent.id,
                "{\"task\":\"batch-default\",\"runtime\":\"acp\"}");
        var json = JsonParser.parseString(reply).getAsJsonObject();

        assertEquals("COMPLETED", json.get("status").getAsString(),
                "default-mode (batch) acp spawn against a working harness must report COMPLETED");
        assertEquals(MARKER + "batch-default", json.get("reply").getAsString(),
                "batch is one-shot capture: the harness stdout (marker + task-from-stdin) is the child reply");

        long runId = Long.parseLong(json.get("run_id").getAsString());
        JPA.em().clear();
        SubagentRun run = SubagentRun.findById(runId);
        assertNotNull(run, "the default-batch acp spawn must persist a SubagentRun row");
        assertEquals(SubagentRun.Status.COMPLETED, run.status,
                "the persisted default-batch acp run must be COMPLETED");
        assertEquals(MARKER + "batch-default", run.outcome,
                "COMPLETED batch run's outcome is the harness reply");
    }

    // ─── acp model override (HarnessModelBinding) ────────────────────────────

    @Test
    void refusesAnOverrideTheHarnessCannotTake() throws Exception {
        // Default harness (generic) has no model surface: a per-spawn modelId must be
        // refused up front, naming the harness — never launched and silently ignored.
        ConfigService.set(SubagentSpawnTool.ACP_COMMAND_KEY, harness.toString());
        var parent = grantedAgent("p-acp-model-generic");
        commitAndReopen();

        var reply = invokeOnVirtualThread(parent.id,
                "{\"task\":\"x\",\"runtime\":\"acp\",\"modelId\":\"qwen-test\"}");

        assertTrue(reply.startsWith("Error:") && reply.contains("generic"),
                "a model override on the generic harness must be refused, naming the harness: " + reply);
    }

    @Test
    void refusesAnEndpointOverrideOnAModelOnlyHarness() throws Exception {
        // pi takes --model but resolves providers itself: a provider override is refused
        // rather than mistranslated into pi's namespace. The provider exists, so the
        // refusal is specifically the harness's.
        ConfigService.set(SubagentSpawnTool.ACP_COMMAND_KEY, harness.toString());
        ConfigService.set(SubagentSpawnTool.ACP_HARNESS_KEY, "pi");
        ConfigService.set("provider.acp-test-prov.baseUrl", "http://127.0.0.1:1/v1");
        ConfigService.set("provider.acp-test-prov.apiKey", "k");
        ProviderRegistry.refresh();
        var parent = grantedAgent("p-acp-model-pi-endpoint");
        commitAndReopen();

        var reply = invokeOnVirtualThread(parent.id,
                "{\"task\":\"x\",\"runtime\":\"acp\",\"modelProvider\":\"acp-test-prov\",\"modelId\":\"m\"}");

        assertTrue(reply.startsWith("Error:") && reply.contains("harness 'pi'") && reply.contains("acp-test-prov"),
                "pi must refuse a provider override, naming both: " + reply);
        assertFalse(reply.contains("not configured"),
                "the refusal must be the harness's, not a missing-provider one: " + reply);
    }

    @Test
    void opencodeOverAcpRefusesAnEndpointFromJclaw() throws Exception {
        AcpCapabilityCatalog.setLaunchCommandForTest("opencode", "opencode acp");
        ConfigService.set(SubagentSpawnTool.ACP_COMMAND_KEY, harness.toString());
        ConfigService.set(SubagentSpawnTool.ACP_HARNESS_KEY, "opencode");
        ConfigService.set("provider.acp-test-prov.baseUrl", "http://127.0.0.1:1/v1");
        ConfigService.set("provider.acp-test-prov.apiKey", "k");
        ProviderRegistry.refresh();
        var parent = grantedAgent("p-acp-model-opencode-endpoint");
        commitAndReopen();

        var reply = invokeOnVirtualThread(parent.id,
                "{\"task\":\"x\",\"runtime\":\"acp\",\"modelProvider\":\"acp-test-prov\",\"modelId\":\"m\"}");

        assertEquals("Error: harness 'opencode' resolves providers from its own configuration, so JClaw cannot point it "
                + "at provider 'acp-test-prov'. Override the model only.", reply);
    }

    @Test
    void refusesAModelIdTheHarnessCouldReadAsAnOptionFromTheSpawnOrTheSettingsDefault() throws Exception {
        ConfigService.set(SubagentSpawnTool.ACP_COMMAND_KEY, harness.toString());
        ConfigService.set(SubagentSpawnTool.ACP_HARNESS_KEY, "pi");
        var parent = grantedAgent("p-acp-model-option");
        ConversationService.create(parent, "web", "u-acp-model-option");
        commitAndReopen();
        var refusal = "Error: '--version' cannot be a model id: a coding harness could read one that starts with '-' as an option, "
                + "and none holds a space or a control character.";
        try {
            assertEquals(refusal, invokeOnVirtualThread(parent.id,
                    "{\"task\":\"x\",\"runtime\":\"acp\",\"modelId\":\"--version\"}"));

            ConfigService.set(SubagentSpawnTool.ACP_MODEL_ID_KEY, "--version");
            commitAndReopen();
            assertEquals(refusal, invokeOnVirtualThread(parent.id, "{\"task\":\"x\",\"runtime\":\"acp\"}"));
        } finally {
            ConfigService.set(SubagentSpawnTool.ACP_MODEL_ID_KEY, "");
        }
    }

    @Test
    void refusesAProviderJclawHasNoEndpointFor() throws Exception {
        ConfigService.set(SubagentSpawnTool.ACP_COMMAND_KEY, harness.toString());
        ConfigService.set(SubagentSpawnTool.ACP_HARNESS_KEY, "claude");
        var parent = grantedAgent("p-acp-model-noprov");
        commitAndReopen();

        var reply = invokeOnVirtualThread(parent.id,
                "{\"task\":\"x\",\"runtime\":\"acp\",\"modelProvider\":\"no-such-provider\",\"modelId\":\"m\"}");

        assertTrue(reply.startsWith("Error:") && reply.contains("no-such-provider")
                        && reply.contains("not configured"),
                "an unconfigured provider must be refused before any launch: " + reply);
    }

    @Test
    void settingsDefaultReachesTheHarnessArgv() throws Exception {
        // pi (batch, no pi-acp adapter on this host) runs the wrapper path: the Settings
        // default model must land on the argv as --model, and the transcript must carry
        // the override step. The harness stand-in echoes its argv before the task.
        Assumptions.assumeTrue(AcpCapabilityCatalog.stdioAcpLaunchCommand("pi") == null,
                "a pi-acp adapter on PATH would route this run over ACP instead of the wrapper");
        var argvHarness = Files.createTempFile("jclaw-acp-argv-harness-", ".sh");
        Files.writeString(argvHarness, "#!/bin/sh\nprintf 'ARGS:%s|' \"$@\"\ncat\n");
        argvHarness.toFile().setExecutable(true, false);
        try {
            ConfigService.set(SubagentSpawnTool.ACP_COMMAND_KEY, argvHarness.toString());
            ConfigService.set(SubagentSpawnTool.ACP_HARNESS_KEY, "pi");
            ConfigService.set(SubagentSpawnTool.ACP_MODEL_ID_KEY, "qwen-test");
            var parent = grantedAgent("p-acp-model-argv");
            ConversationService.create(parent, "web", "u-acp-model-argv");
            commitAndReopen();

            var reply = invokeOnVirtualThread(parent.id,
                    "{\"task\":\"model-default\",\"runtime\":\"acp\"}");
            var json = JsonParser.parseString(reply).getAsJsonObject();

            assertEquals("COMPLETED", json.get("status").getAsString(), reply);
            assertEquals("ARGS:--model|ARGS:qwen-test|model-default", json.get("reply").getAsString(),
                    "the Settings default must reach the harness as --model <id> ahead of the stdin task");

            long runId = Long.parseLong(json.get("run_id").getAsString());
            JPA.em().clear();
            SubagentRun run = SubagentRun.findById(runId);
            assertNotNull(run);
            List<Message> steps = Message.find("conversation = ?1 AND messageKind = ?2",
                    run.childConversation, SubagentSpawnTool.MESSAGE_KIND_CODINGRUN_STEP).fetch();
            assertTrue(steps.stream().anyMatch(m -> m.content.contains("model override qwen-test")),
                    "the run transcript must record the override: " + steps.stream().map(m -> m.content).toList());
        } finally {
            ConfigService.set(SubagentSpawnTool.ACP_MODEL_ID_KEY, "");
            Files.deleteIfExists(argvHarness);
        }
    }

    @Test
    void spawnArgsWinOverTheSettingsDefault() throws Exception {
        Assumptions.assumeTrue(AcpCapabilityCatalog.stdioAcpLaunchCommand("pi") == null,
                "a pi-acp adapter on PATH would route this run over ACP instead of the wrapper");
        var argvHarness = Files.createTempFile("jclaw-acp-argv-harness-", ".sh");
        Files.writeString(argvHarness, "#!/bin/sh\nprintf 'ARGS:%s|' \"$@\"\ncat\n");
        argvHarness.toFile().setExecutable(true, false);
        try {
            ConfigService.set(SubagentSpawnTool.ACP_COMMAND_KEY, argvHarness.toString());
            ConfigService.set(SubagentSpawnTool.ACP_HARNESS_KEY, "pi");
            ConfigService.set(SubagentSpawnTool.ACP_MODEL_ID_KEY, "settings-model");
            var parent = grantedAgent("p-acp-model-arg-wins");
            ConversationService.create(parent, "web", "u-acp-model-arg-wins");
            commitAndReopen();

            var reply = invokeOnVirtualThread(parent.id,
                    "{\"task\":\"t\",\"runtime\":\"acp\",\"modelId\":\"spawn-model\"}");
            var json = JsonParser.parseString(reply).getAsJsonObject();

            assertEquals("COMPLETED", json.get("status").getAsString(), reply);
            assertEquals("ARGS:--model|ARGS:spawn-model|t", json.get("reply").getAsString(),
                    "the per-spawn modelId must win over the Settings default");
        } finally {
            ConfigService.set(SubagentSpawnTool.ACP_MODEL_ID_KEY, "");
            Files.deleteIfExists(argvHarness);
        }
    }

    /** A non-main agent explicitly granted the acp capability. */
    private Agent grantedAgent(String name) {
        var agent = AgentService.create(name, "test-provider", "test-model");
        agent.enabled = true;
        agent.acpAllowed = true;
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
                // A harness's model and endpoint overrides are main's to pick (JF-286); these cases test the
                // harness's own validation of one, with a custom parent standing in for main.
                resultRef.set(SubagentSpawnTool.callWithModelChoiceForTest(() -> tool.execute(argsJson, parent)));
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
