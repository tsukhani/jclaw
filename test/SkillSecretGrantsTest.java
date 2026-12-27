import agents.SkillLoader;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import models.Agent;
import models.AgentSkillConfig;
import models.AgentToolConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.db.jpa.JPA;
import services.AgentService;
import services.ConfigService;
import services.EventLogger;
import services.SkillSecrets;
import services.SkillSettings;
import services.Tx;
import services.secrets.SecretGrant;
import services.secrets.SecretGrants;
import tools.ShellExecTool;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;

/**
 * JF-324: which shell commands get a skill's secrets, and what one that does sees. A command gets a secret when it
 * names it or runs in its skill's folder, and only while it runs; its environment and output hold a placeholder,
 * never the value, and the value reaches only the secret's host.
 */
class SkillSecretGrantsTest extends TransactionalUnitTest {

    private static final String VALUE = "fake-api-key-jf324-91d3";
    private static final Pattern PLACEHOLDER = Pattern.compile("jclaw-secret-[a-z2-7]{32}");
    /** The event {@link #changeOtherKey} logs. */
    private static final String REPLACED = "INFO Secret OTHER_KEY replaced for skill demo, sent only to other.example.com";

    private Agent agent;
    private Path workspace;
    private SecretProxyFixture stub;

    @BeforeEach
    void seed() throws Exception {
        stub = new SecretProxyFixture();
        var name = "jf324-" + UUID.randomUUID().toString().substring(0, 8);
        agent = AgentService.create(name, "openrouter", "gpt-4.1");
        workspace = AgentService.workspacePath(name);
        for (var skill : List.of("demo", "demo-two")) {
            Files.createDirectories(workspace.resolve("skills/" + skill));
            Files.writeString(workspace.resolve("skills/" + skill + "/SKILL.md"),
                    "---\nname: " + skill + "\ndescription: test skill\n---\n# " + skill + "\n");
        }
        Tx.run(() -> {
            SkillSecrets.put(agent, "demo", "API_KEY", VALUE, List.of(SecretProxyFixture.BOUND + ":" + stub.port()));
            SkillSecrets.put(agent, "demo", "OTHER_KEY", "fake-other-value", List.of("other.example.com"));
            SkillSecrets.put(agent, "demo-two", "TWO_KEY", "fake-two-value", List.of("two.example.com"));
        });
    }

    @AfterEach
    void cleanUp() {
        stub.close();
        AgentService.delete(Agent.findById(agent.id));
    }

    private void declare(String skill, String lines) throws Exception {
        Files.writeString(workspace.resolve("skills/" + skill + "/SKILL.md"),
                "---\nname: " + skill + "\ndescription: test skill\n---\n# " + skill + "\n\n```secrets\n" + lines + "```\n");
    }

    private List<String> given(String command) {
        return given(command, workspace);
    }

    private List<String> given(String command, Path workdir) {
        try (SecretGrant grant = SecretGrants.forCommand(agent, command, workdir, false)) {
            return grant == null ? List.of() : grant.names();
        }
    }

    @Test
    void aCommandGetsOnlyTheSecretsItNamesOrWhoseSkillFolderItRuns() {
        assertEquals(List.of("API_KEY"), given("curl -H \"X-Api-Key: $API_KEY\" https://api.example.com/"));
        assertEquals(List.of("API_KEY"), given("echo ${API_KEY}"));
        assertEquals(List.of(), given("echo $API_KEYS $OTHER"));
        assertEquals(List.of("API_KEY", "OTHER_KEY"), given("bash skills/demo/run.sh list"));
        assertEquals(List.of("API_KEY", "OTHER_KEY"), given("./skills/demo/run.sh"));
        assertEquals(List.of("TWO_KEY"), given("bash skills/demo-two/run.sh"));
        assertEquals(List.of("API_KEY", "OTHER_KEY"), given("ls", workspace.resolve("skills/demo")));
        assertEquals(List.of(), given("ls skills/ && cat notes/skills/demonstration.txt"));
        assertEquals(List.of(), given("echo hello"));
    }

    @Test
    void aDisabledSkillGivesNoSecret() {
        Tx.run(() -> {
            var config = new AgentSkillConfig();
            config.agent = Agent.findById(agent.id);
            config.skillName = "demo";
            config.enabled = false;
            config.save();
        });
        SkillLoader.clearCache();
        assertEquals(List.of(), given("bash skills/demo/run.sh"));
        assertEquals(List.of("TWO_KEY"), given("bash skills/demo-two/run.sh"));
    }

    /**
     * JF-348: a skill that still needs one secret is not offered to the agent, yet it keeps giving the secrets it
     * holds, which another skill may declare.
     */
    @Test
    void aSkillStillWaitingForASecretKeepsGivingTheOnesItHolds() throws Exception {
        declare("demo", "API_KEY=api.example.com      # held\nNOT_YET=api.example.com      # not provided\n");
        declare("demo-two", "TWO_KEY=two.example.com      # its own\nAPI_KEY=api.example.com      # demo's\n");
        SkillLoader.clearCache();

        var offered = Tx.run(() -> SkillLoader.loadSkills(agent.name).stream().map(s -> s.name()).toList());
        assertEquals(List.of("demo-two"), offered, "demo is not runnable; demo-two is, on the key demo holds");
        assertEquals(List.of("API_KEY"), given("curl -H \"X-Key: $API_KEY\" https://api.example.com/"));
        assertEquals(List.of("API_KEY", "OTHER_KEY"), given("bash skills/demo/run.sh"));
    }

    /**
     * A subagent runs in its owner's workspace, and a skill often asks for a tool a subagent lacks, which hides the
     * skill from the subagent's own list. Its commands still get the owner's secrets: the skill is enabled on the owner.
     */
    @Test
    void aSubagentsCommandGetsTheSecretsOfASkillEnabledOnItsOwner() throws Exception {
        Files.writeString(workspace.resolve("skills/demo/SKILL.md"),
                "---\nname: demo\ndescription: test skill\nmetadata:\n  jclaw-tools: filesystem\n---\n# demo\n");
        var sub = Tx.run(() -> {
            var child = AgentService.create(agent.name + "-sub", "openrouter", "gpt-4.1", null, null, false,
                    Agent.findById(agent.id));
            var off = new AgentToolConfig();
            off.agent = child;
            off.toolName = "filesystem";
            off.enabled = false;
            off.save();
            return child;
        });
        SkillLoader.clearCache();
        try {
            assertTrue(SkillLoader.loadSkills(sub.name).stream().noneMatch(s -> s.name().equals("demo")),
                    "the fixture must hide the skill from the subagent's own list, or the test proves nothing");
            try (SecretGrant grant = SecretGrants.forCommand(sub, "bash skills/demo/run.sh", workspace, false)) {
                assertEquals(List.of("API_KEY", "OTHER_KEY"), grant == null ? List.of() : grant.names());
            }
        } finally {
            Tx.run(() -> AgentService.delete(Agent.findById(sub.id)));
        }
    }

    @Test
    void aSecretNameIsUsedOnceOnAnAgent() {
        var refused = assertThrows(SkillSecrets.Refused.class, () -> Tx.run(() ->
                SkillSecrets.put(agent, "demo-two", "API_KEY", "v", List.of("a.example.com"))));
        assertEquals("Skill 'demo' on this agent already has a secret named API_KEY. A command finds a secret by its name,"
                + " so each name is used once on an agent; that skill's commands can use it too.", refused.reason());
    }

    @Test
    void aShellCommandSeesAPlaceholderAndItsRequestReachesTheHostWithTheValue() {
        var previous = ConfigService.get("shell.allowlist", null);
        ConfigService.set("shell.allowlist", "curl,echo,printenv");
        try {
            var tool = new ShellExecTool();
            var echoed = run(tool, "echo \"$API_KEY\"");
            assertTrue(PLACEHOLDER.matcher(echoed.strip()).matches(), echoed);

            var fetched = run(tool, "curl -sS -H \"X-Api-Key: $API_KEY\" https://" + SecretProxyFixture.BOUND + ":" + stub.port()
                    + "/echo");
            assertFalse(fetched.contains(VALUE), fetched);
            assertTrue(PLACEHOLDER.matcher(fetched.lines().filter(l -> l.startsWith("x-api-key=")).findFirst().orElseThrow()
                    .substring("x-api-key=".length())).matches(), fetched);
            assertEquals(VALUE, stub.received.getFirst().header("X-Api-Key"));

            assertEquals("proxy=[]", run(tool, "echo \"proxy=[$HTTPS_PROXY]\"").strip(),
                    "a command that names no secret gets no proxy");
        } finally {
            if (previous == null) ConfigService.delete("shell.allowlist");
            else ConfigService.set("shell.allowlist", previous);
        }
    }

    /**
     * The bundle a command is told to trust is JClaw's file: every sandboxed command can read it, on Linux too, where
     * a custom agent's sandbox has a temp folder of its own, and none can remove or replace it.
     */
    @Test
    void aSandboxedCommandCanReadTheTrustBundleAndCannotRemoveIt() {
        var previous = ConfigService.get("shell.allowlist", null);
        ConfigService.set("shell.allowlist", "echo,test,rm");
        try {
            var out = run(new ShellExecTool(), "test -n \"$API_KEY\" && test -r \"$SSL_CERT_FILE\" && echo readable;"
                    + " rm -f \"$SSL_CERT_FILE\" \"$NODE_EXTRA_CA_CERTS\" 2>/dev/null; test -r \"$SSL_CERT_FILE\" && echo kept");
            assertEquals("readable\nkept", out.strip());
        } finally {
            if (previous == null) ConfigService.delete("shell.allowlist");
            else ConfigService.set("shell.allowlist", previous);
        }
    }

    /** JF-357: a setting is the plain value, given under the rule that gives a secret, in the background too. */
    @Test
    void aCommandGetsTheSettingsItNamesAsPlainValues() {
        Tx.run(() -> {
            SkillSettings.put(agent, "demo", "SITE_URL", "https://site.example.org/app");
            SkillSettings.put(agent, "demo-two", "TWO_URL", "https://two.example.org");
        });
        assertEquals(Map.of("SITE_URL", "https://site.example.org/app"), SecretGrants.settingsFor(agent, "echo $SITE_URL", workspace));
        assertEquals(Map.of("SITE_URL", "https://site.example.org/app"),
                SecretGrants.settingsFor(agent, "bash skills/demo/run.sh", workspace));
        assertEquals(Map.of(), SecretGrants.settingsFor(agent, "echo $SITE_URLS hello", workspace));

        var previous = ConfigService.get("shell.allowlist", null);
        ConfigService.set("shell.allowlist", "echo");
        try {
            assertEquals("[https://site.example.org/app]", run(new ShellExecTool(), "echo \"[$SITE_URL]\"").strip());
            var background = JsonParser.parseString(SecretGrants.callWithUpstreamForTest(stub.upstream(), () -> new ShellExecTool()
                    .execute("{\"command\":\"echo \\\"[$SITE_URL]\\\"\",\"background\":true}", agent))).getAsJsonObject();
            assertTrue(background.get("output").getAsString().contains("[https://site.example.org/app]"),
                    background.get("output").getAsString());
        } finally {
            if (previous == null) ConfigService.delete("shell.allowlist");
            else ConfigService.set("shell.allowlist", previous);
        }

        Tx.run(() -> {
            var config = new AgentSkillConfig();
            config.agent = Agent.findById(agent.id);
            config.skillName = "demo";
            config.enabled = false;
            config.save();
        });
        SkillLoader.clearCache();
        assertEquals(Map.of(), SecretGrants.settingsFor(agent, "echo $SITE_URL", workspace), "a switched-off skill gives none");
    }

    @Test
    void aBackgroundCommandGetsNoSecretAndIsToldSo() {
        var previous = ConfigService.get("shell.allowlist", null);
        ConfigService.set("shell.allowlist", "echo");
        try {
            var result = JsonParser.parseString(SecretGrants.callWithUpstreamForTest(stub.upstream(), () -> new ShellExecTool()
                    .execute("{\"command\":\"echo \\\"[$API_KEY]\\\"\",\"background\":true}", agent))).getAsJsonObject();
            var output = result.get("output").getAsString();
            assertTrue(output.contains("[A background command is given no skill secrets: run it in the foreground to use"
                    + " them.]"), output);
            assertFalse(PLACEHOLDER.matcher(output).find(), output);
        } finally {
            if (previous == null) ConfigService.delete("shell.allowlist");
            else ConfigService.set("shell.allowlist", previous);
        }
    }

    /** Commits this test's transaction, its seed included, so another transaction or thread reads what it wrote. */
    private static void commitTestTransaction() {
        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();
    }

    /** Changes OTHER_KEY's value in the ambient transaction and re-checks the running commands once it commits. */
    private void changeOtherKey() {
        Agent owner = Agent.findById(agent.id);
        SkillSecrets.put(owner, "demo", "OTHER_KEY", "fake-other-value-changed", List.of("other.example.com"));
        SecretGrants.reconcileAfterCommit(owner);
    }

    /** The level and message of each event logged for this test's agent. */
    private List<String> ownEvents(List<EventLogger.Captured> events) {
        return events.stream().filter(e -> agent.name.equals(e.agentId())).map(e -> e.level() + " " + e.message()).toList();
    }

    /**
     * A change's reconcile reads in a transaction of its own while its caller, still holding the one that committed,
     * waits for it: an interrupt arriving meanwhile leaves every grant re-checked, the changed secret stopped and the
     * rest kept, rather than every secret stopped as if the read had failed, and the caller keeps its interrupt.
     */
    @Test
    void anInterruptedReconcileStillRechecksEachSecretAndKeepsTheInterrupt() {
        commitTestTransaction();
        try (SecretGrant grant = SecretGrants.forCommand(agent, "bash skills/demo/run.sh", workspace, false)) {
            assertNotNull(grant);
            assertEquals(List.of("API_KEY", "OTHER_KEY"), grant.names());
            // Fires first, Hibernate keeping registration order; safe: the reconcile reads on another thread, the connection pooled.
            Tx.afterCommit(() -> Thread.currentThread().interrupt());
            changeOtherKey();

            var keptInterrupt = new AtomicBoolean();
            var events = EventLogger.captureForTest(() -> {
                try {
                    JPA.em().getTransaction().commit();
                } finally {
                    // Cleared before begin(), so the interrupt reaches nothing past the reconcile.
                    keptInterrupt.set(Thread.interrupted());
                    JPA.em().getTransaction().begin();
                }
            });

            assertTrue(keptInterrupt.get(), "the reconcile's caller keeps its interrupt");
            assertEquals(List.of("API_KEY"), grant.names());
            assertEquals(List.of("INFO A running command can no longer send the secrets OTHER_KEY"), ownEvents(events));
        }
    }

    private record Opened(List<String> names, List<String> events) {}

    /**
     * The secrets {@code bash skills/demo/run.sh} holds once open, and the events logged meanwhile, opened as the shell
     * tool opens one, on a thread of its own holding no transaction, with OTHER_KEY changed and committed after its
     * secrets were chosen and {@code rescan} run in the skill scan that re-checks them. The hook is that thread's own,
     * so it reaches the scan only because a thread holding no transaction reads where it is.
     */
    private Opened openedAcrossAChange(Runnable rescan) throws InterruptedException {
        commitTestTransaction();
        var changed = new AtomicBoolean();
        var opened = new AtomicReference<Opened>();
        var failure = new AtomicReference<Throwable>();
        var thread = Thread.ofPlatform().daemon().start(() -> {
            try {
                var names = new AtomicReference<List<String>>();
                var events = EventLogger.captureForTest(() -> names.set(SkillLoader.callWithScanHookForTest(() -> {
                    if (changed.get()) rescan.run();
                }, () -> SecretGrants.callWithChosenHookForTest(() -> {
                    Tx.run(this::changeOtherKey);
                    changed.set(true);
                }, () -> {
                    try (SecretGrant grant = SecretGrants.forCommand(agent, "bash skills/demo/run.sh", workspace, false)) {
                        return grant == null ? null : grant.names();
                    }
                }))));
                opened.set(new Opened(names.get(), ownEvents(events)));
            } catch (Throwable t) {
                failure.set(t);
            }
        });
        assertTrue(thread.join(Duration.ofSeconds(60)), "the command did not open within 60 s");
        if (failure.get() != null) throw new AssertionError(failure.get());
        return opened.get();
    }

    @Test
    void aCommandOpenedAcrossAChangeOnAThreadWithNoTransactionLosesOnlyTheChangedSecret() throws Exception {
        var opened = openedAcrossAChange(() -> { });
        assertEquals(List.of("API_KEY"), opened.names());
        assertEquals(List.of(REPLACED, "INFO A running command can no longer send the secrets OTHER_KEY",
                "INFO A command was given the secrets API_KEY"), opened.events());
    }

    /** A re-check whose read fails stops every secret, one the change left alone included, and says why. */
    @Test
    void aRecheckWhoseReadFailsStopsEverySecretAndSaysWhy() throws Exception {
        var opened = openedAcrossAChange(() -> {
            throw new IllegalStateException("the skill scan failed");
        });
        assertEquals(List.of(), opened.names());
        assertEquals(List.of(REPLACED,
                "WARN Could not check the running commands' secrets after a change, so they are stopped:"
                        + " java.lang.IllegalStateException: the skill scan failed",
                "INFO A running command can no longer send the secrets API_KEY, OTHER_KEY"), opened.events());
    }

    private String run(ShellExecTool tool, String command) {
        var args = new JsonObject();
        args.addProperty("command", command);
        var raw = SecretGrants.callWithUpstreamForTest(stub.upstream(), () -> tool.execute(args.toString(), agent));
        var result = JsonParser.parseString(raw).getAsJsonObject();
        assertEquals(0, result.get("exitCode").getAsInt(), raw);
        return result.get("output").getAsString();
    }
}
