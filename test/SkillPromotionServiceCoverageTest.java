import agents.SkillLoader;
import com.google.gson.JsonParser;
import llm.ProviderRegistry;
import models.Agent;
import models.AgentSkillAllowedTool;
import models.AgentToolConfig;
import models.SkillRegistryTool;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.test.Fixtures;
import services.AgentService;
import services.EventLogger;
import services.EventLogger.Captured;
import services.NotificationBus;
import services.SkillPromotionService;
import services.SkillSanitizer;
import services.SkillSecrets;
import services.SkillVaultConverter;
import services.Tx;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map.Entry;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiPredicate;

/**
 * Supplemental coverage for {@code SkillPromotionService} — focuses on the
 * branches NOT exercised by {@code SkillPromotionServiceTest} (primitive
 * helpers) or {@code SkillAllowlistTest} (install/revoke happy paths):
 * <ul>
 *     <li>{@code validateToolRequirements} — missing tool catalog overlap.</li>
 *     <li>{@code promoteInBackground} — capability gate denials, hash-noop
 *         shortcut, downgrade refusal, malware refusal.</li>
 *     <li>{@code copyToAgentWorkspace} replace-existing path.</li>
 *     <li>{@code atomicSwap} rollback on a move failure.</li>
 * </ul>
 *
 * <p>Each test points the global skills registry at a fresh temp dir so the
 * repo's shipped {@code skills/} folder cannot contaminate assertions. Agent
 * workspaces are scrubbed in {@code @AfterEach}.
 */
class SkillPromotionServiceCoverageTest extends TransactionalUnitTest {

    private Path globalSkillsDir;
    private final List<String> seededAgentNames = new ArrayList<>();

    @BeforeEach
    void setup() throws Exception {
        Fixtures.deleteDatabase();
        globalSkillsDir = Files.createTempDirectory("skill-promotion-cov-");
        SkillsPathFixture.point(globalSkillsDir);
        SkillLoader.clearCache();
    }

    @AfterEach
    void teardown() throws Exception {
        if (globalSkillsDir != null && Files.exists(globalSkillsDir)) {
            SkillPromotionService.deleteRecursive(globalSkillsDir);
        }
        SkillsPathFixture.restore();
        SkillLoader.clearCache();
        for (var name : seededAgentNames) {
            try {
                var ws = AgentService.workspacePath(name);
                if (Files.exists(ws)) SkillPromotionService.deleteRecursive(ws);
            } catch (Exception _) {}
        }
        seededAgentNames.clear();
        // Drop SkillRegistryTool rows seeded by syncAgentAllowlistMirrorsRegistry
        // (the only test in this class that inserts them) so leftover rows can't
        // leak into the next test's SkillRegistryTool.findBySkill calls.
        SkillRegistryTool.deleteBySkill("demo");
        SkillRegistryTool.deleteBySkill("phantom");
    }

    // ==================== Helpers ====================

    private Agent createAgent(String name) {
        seededAgentNames.add(name);
        return AgentService.create(name, "openrouter", "gpt-4.1");
    }

    private static void writeSkillMd(Path dir, String name, String version, String... commands) throws Exception {
        Files.createDirectories(dir);
        var cmdList = commands.length == 0 ? "[]"
                : "[" + String.join(", ", Arrays.stream(commands)
                        .map(c -> "\"" + c + "\"").toList()) + "]";
        Files.writeString(dir.resolve("SKILL.md"),
                "---\n"
              + "name: " + name + "\n"
              + "description: test skill\n"
              + "version: " + version + "\n"
              + "commands: " + cmdList + "\n"
              + "---\n"
              + "# " + name + "\n");
    }

    /**
     * Subscribe to NotificationBus, run {@code trigger}, then block until an
     * event with the given {@code type} fires (or {@code timeout} elapses).
     * Returns the SSE payload of the first matching event, or {@code null} on
     * timeout — caller assertions decide whether absence is acceptable.
     */
    private String waitForEvent(String type, Runnable trigger, Duration timeout) throws InterruptedException {
        var latch = new CountDownLatch(1);
        var holder = new AtomicReference<String>();
        var off = NotificationBus.subscribe(payload -> {
            if (payload.contains("\"type\":\"" + type + "\"") && holder.compareAndSet(null, payload)) {
                latch.countDown();
            }
        });
        try {
            trigger.run();
            if (!latch.await(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
                return null;
            }
            return holder.get();
        } finally {
            off.run();
        }
    }

    // ==================== validateToolRequirements ====================

    @Test
    void validateToolRequirementsPassesWhenSkillFileAbsent() {
        // No global skill on disk → validation is a no-op pass.
        var agent = createAgent("vtool-no-skill");
        var result = SkillPromotionService.validateToolRequirements(agent, "no-such-skill");
        assertTrue(result.ok(), "missing SKILL.md must short-circuit to ok");
        assertNull(result.message());
    }

    @Test
    void validateToolRequirementsPassesWhenSkillDeclaresNoTools() throws Exception {
        var agent = createAgent("vtool-empty-tools");
        var dir = globalSkillsDir.resolve("empty-tools");
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("SKILL.md"),
                "---\nname: empty-tools\ndescription: test\nversion: 1.0.0\n---\n# body\n");

        var result = SkillPromotionService.validateToolRequirements(agent, "empty-tools");
        assertTrue(result.ok(), "skill with no tools: declaration passes");
    }

    @Test
    void validateToolRequirementsFailsWithUnknownTools() throws Exception {
        var agent = createAgent("vtool-unknown");
        var dir = globalSkillsDir.resolve("needs-fake");
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("SKILL.md"), """
                ---
                name: needs-fake
                description: depends on a tool that does not exist
                version: 1.0.0
                tools: [definitely_not_a_real_tool_name_xyz]
                ---
                # body
                """);

        var result = SkillPromotionService.validateToolRequirements(agent, "needs-fake");
        assertFalse(result.ok(), "unknown tool dependency must fail validation");
        assertNotNull(result.message());
        assertTrue(result.message().contains("definitely_not_a_real_tool_name_xyz"),
                "error message names the offending tool: " + result.message());
        assertTrue(result.message().contains("vtool-unknown"),
                "error message names the agent: " + result.message());
    }

    // ==================== copyToAgentWorkspace — replace existing ====================

    @Test
    void copyToAgentWorkspaceReplacesExisting() throws Exception {
        var agent = createAgent("copy-replace-agent");

        var skillDir = globalSkillsDir.resolve("demo");
        writeSkillMd(skillDir, "demo", "1.0.0");

        // First install
        SkillPromotionService.copyToAgentWorkspace(agent, "demo");
        var workspaceMd = AgentService.workspacePath(agent.name)
                .resolve("skills").resolve("demo").resolve("SKILL.md");
        assertTrue(Files.exists(workspaceMd));

        // Update the global copy, then re-install — copyToAgentWorkspace must
        // overwrite the existing workspace folder (the {@code replacing} branch
        // in the atomic-swap path).
        writeSkillMd(skillDir, "demo", "2.0.0");
        SkillPromotionService.copyToAgentWorkspace(agent, "demo");

        assertEquals("2.0.0", skillVersion(Files.readString(workspaceMd)),
                "second copy must overwrite the workspace copy with the new version");
    }

    // ==================== promoteInBackground — gates ====================

    @Test
    void promoteRefusedWhenAgentNotFound() throws Exception {
        var agent = createAgent("promote-bogus-id");
        var workspaceSkillDir = AgentService.workspacePath(agent.name)
                .resolve("skills").resolve("nope");
        Files.createDirectories(workspaceSkillDir);
        writeSkillMd(workspaceSkillDir, "nope", "1.0.0");

        var payload = waitForEvent("skill.promote_failed",
                () -> SkillPromotionService.promoteInBackground(workspaceSkillDir, "nope", 9_999_999L),
                Duration.ofSeconds(2));
        assertNotNull(payload, "publishes skill.promote_failed when the agent id is unknown");
        assertTrue(payload.contains("Requesting agent not found"),
                "error message indicates missing agent: " + payload);
    }

    @Test
    void promoteRefusedWhenAgentLacksSkillCreator() throws Exception {
        var agent = createAgent("promote-no-creator");
        var workspaceSkillDir = AgentService.workspacePath(agent.name)
                .resolve("skills").resolve("alpha");
        Files.createDirectories(workspaceSkillDir);
        writeSkillMd(workspaceSkillDir, "alpha", "1.0.0");

        var payload = waitForEvent("skill.promote_failed",
                () -> SkillPromotionService.promoteInBackground(workspaceSkillDir, "alpha", agent.id),
                Duration.ofSeconds(2));
        assertNotNull(payload, "must publish skill.promote_failed when capability missing");
        assertTrue(payload.contains("skill-creator capability"),
                "error message mentions the missing capability: " + payload);
        // Nothing should land in the global registry
        assertFalse(Files.exists(globalSkillsDir.resolve("alpha").resolve("SKILL.md")),
                "global registry must not receive the skill when capability gate fails");
    }

    @Test
    void isIdenticalToGlobalPublishesPromoteNoopForByteIdenticalCopies() throws Exception {
        // Tests the isIdenticalToGlobal predicate directly rather than driving
        // it through promoteInBackground — a future refactor that moved
        // sanitizeWithLlm (a real LLM HTTP call) earlier than the hash-equal
        // short-circuit would silently take this test to the network. The
        // predicate publishes skill.promote_noop as a side effect, so calling
        // it directly is sufficient to pin the noop-event contract.
        var agent = createAgent("promote-identical");

        // Author "alpha" in BOTH global and workspace with identical content.
        // Same generator function on both sides guarantees the bytes match.
        var globalAlpha = globalSkillsDir.resolve("alpha");
        writeSkillMd(globalAlpha, "alpha", "1.0.0");

        var workspaceAlpha = AgentService.workspacePath(agent.name)
                .resolve("skills").resolve("alpha");
        writeSkillMd(workspaceAlpha, "alpha", "1.0.0");
        SkillLoader.clearCache();

        var payload = waitForEvent("skill.promote_noop",
                () -> assertTrue(
                        SkillPromotionService.isIdenticalToGlobal(workspaceAlpha, globalAlpha, "alpha"),
                        "byte-identical workspace + global must short-circuit to true"),
                Duration.ofSeconds(2));
        assertNotNull(payload, "publishes skill.promote_noop when workspace and global are byte-identical");
        assertTrue(payload.contains("identical"), "noop reason mentions identical: " + payload);
    }

    @Test
    void isDowngradePublishesPromoteFailedForOlderWorkspaceVersion() throws Exception {
        // Tests the isDowngrade predicate directly rather than driving it
        // through promoteInBackground — see the noop test above for the same
        // rationale. The predicate publishes skill.promote_failed as a side
        // effect, so calling it directly is sufficient to pin the contract.
        var agent = createAgent("promote-downgrade");

        // Global is at 2.0.0, workspace at 1.0.0 — downgrade
        var globalAlpha = globalSkillsDir.resolve("alpha");
        writeSkillMd(globalAlpha, "alpha", "2.0.0");

        var workspaceAlpha = AgentService.workspacePath(agent.name)
                .resolve("skills").resolve("alpha");
        writeSkillMd(workspaceAlpha, "alpha", "1.0.0");
        SkillLoader.clearCache();

        var payload = waitForEvent("skill.promote_failed",
                () -> assertTrue(
                        SkillPromotionService.isDowngrade(workspaceAlpha, globalAlpha, "alpha"),
                        "workspace 1.0.0 vs global 2.0.0 must be detected as a downgrade"),
                Duration.ofSeconds(2));
        assertNotNull(payload, "downgrade must publish skill.promote_failed");
        assertTrue(payload.contains("older than the global version"),
                "downgrade reason surfaced: " + payload);
        // Global must not be replaced — verify the version is still 2.0.0
        assertEquals("2.0.0", skillVersion(Files.readString(globalAlpha.resolve("SKILL.md"))),
                "global skill must remain at the higher version after refused downgrade");
    }

    @Test
    void aSkillThatDeclaresNoNameIsComparedAtItsDeclaredVersion() throws Exception {
        var skillsDir = AgentService.workspacePath(createAgent("promote-nameless").name).resolve("skills");
        writeNamelessSkillMd(globalSkillsDir.resolve("alpha"), "2.0.0");
        writeNamelessSkillMd(skillsDir.resolve("older"), "1.9.0");
        writeNamelessSkillMd(skillsDir.resolve("newer"), "2.0.1");

        assertTrue(SkillPromotionService.isDowngrade(skillsDir.resolve("older"), globalSkillsDir.resolve("alpha"), "alpha"));
        assertFalse(SkillPromotionService.isDowngrade(skillsDir.resolve("newer"), globalSkillsDir.resolve("alpha"), "alpha"));
    }

    private static void writeNamelessSkillMd(Path dir, String version, String... commands) throws Exception {
        writeSkillMd(dir, "unused", version, commands);
        var skillMd = dir.resolve("SKILL.md");
        Files.writeString(skillMd, Files.readString(skillMd).replace("name: unused\n", ""));
    }

    // ==================== syncAgentAllowlistFromRegistry — empty registry ====================

    @Test
    void syncAgentAllowlistClearsRowsWhenRegistryEmpty() {
        var agent = createAgent("sync-empty");

        // Pre-seed a stale row to prove it gets cleared
        var stale = new AgentSkillAllowedTool();
        stale.agent = agent;
        stale.skillName = "phantom";
        stale.toolName = "rm";
        stale.save();
        assertEquals(1, AgentSkillAllowedTool.findByAgentAndSkill(agent, "phantom").size());

        // No SkillRegistryTool rows for "phantom" → sync drops the stale row
        SkillPromotionService.syncAgentAllowlistFromRegistry(agent, "phantom");

        assertEquals(0, AgentSkillAllowedTool.findByAgentAndSkill(agent, "phantom").size(),
                "stale rows must be cleared when registry has no blessings for the skill");
    }

    @Test
    void syncAgentAllowlistMirrorsRegistry() {
        var agent = createAgent("sync-mirror");

        // Seed registry rows
        for (var cmd : List.of("foo", "bar", "baz")) {
            var row = new SkillRegistryTool();
            row.skillName = "demo";
            row.toolName = cmd;
            row.save();
        }

        SkillPromotionService.syncAgentAllowlistFromRegistry(agent, "demo");

        var snapshot = AgentSkillAllowedTool.findByAgentAndSkill(agent, "demo");
        assertEquals(3, snapshot.size());
        var tools = snapshot.stream().map(r -> r.toolName).sorted().toList();
        assertEquals(List.of("bar", "baz", "foo"), tools);
    }

    // ==================== atomicSwap — failure path leaves backup intact ====================

    @Test
    void atomicSwapFailureRestoresBackup() throws Exception {
        var workDir = Files.createTempDirectory("atomic-swap-fail-");
        try {
            var target = workDir.resolve("target");
            var staging = workDir.resolve("staging-does-not-exist"); // intentionally absent
            var backup = workDir.resolve("backup");

            Files.createDirectories(target);
            Files.writeString(target.resolve("keep.txt"), "original");

            Assertions.assertThrows(IOException.class, () ->
                    SkillPromotionService.atomicSwap(target, staging, backup, true),
                    "moving a non-existent staging directory must throw");

            // Failure path: target must still exist with original content, backup gone or restored.
            assertTrue(Files.exists(target.resolve("keep.txt")),
                    "original content must be restored from backup on swap failure");
            assertEquals("original", Files.readString(target.resolve("keep.txt")));
        } finally {
            SkillPromotionService.deleteRecursive(workDir);
        }
    }

    // ==================== promoteInBackground end-to-end (LLM-skipped) ====================

    /**
     * Install skill-creator into {@code agent}'s workspace so
     * {@link SkillPromotionService#hasSkillCreatorCapability} passes. The
     * promotion pipeline's capability gate at the top of
     * {@code promoteInBackground} is exercised in
     * {@link #promoteRefusedWhenAgentLacksSkillCreator}; here we want to push
     * past it to cover the file walk, frontmatter preservation, sanitize
     * pass-through, and atomic-write branches.
     */
    private void installSkillCreatorWorkspace(Agent agent) throws Exception {
        var skillCreatorDir = AgentService.workspacePath(agent.name)
                .resolve("skills").resolve(SkillPromotionService.SKILL_CREATOR_NAME);
        writeSkillMd(skillCreatorDir, SkillPromotionService.SKILL_CREATOR_NAME, "1.0.0");
    }

    /**
     * End-to-end promotion happy path with LLM sanitization short-circuited by
     * absence of a configured provider and no main agent — covers
     * writeToGlobalRegistry, syncRegistryToolRows, atomic swap into the global
     * registry, and the skill.promoted notification.
     */
    @Test
    void promoteEndToEndWritesGlobalRegistryWhenNoLlmConfigured() throws Exception {
        var agent = createAgent("promote-e2e-no-llm");
        installSkillCreatorWorkspace(agent);
        SkillLoader.clearCache();

        // No main agent + no skillsPromotion.provider config → sanitizeWithLlm
        // returns the inputs unchanged (SkillSanitizer.sanitize).
        var workspaceSkillDir = AgentService.workspacePath(agent.name)
                .resolve("skills").resolve("widget");
        writeSkillMd(workspaceSkillDir, "widget", "1.0.0", "echo", "ls");

        var payload = waitForEvent("skill.promoted",
                () -> SkillPromotionService.promoteInBackground(workspaceSkillDir, "widget", agent.id),
                Duration.ofSeconds(5));
        assertNotNull(payload, "must publish skill.promoted after writeToGlobalRegistry");
        assertTrue(payload.contains("\"replaced\":false"), "first promotion is a create: " + payload);

        // Global registry now contains the promoted skill.
        var globalWidget = globalSkillsDir.resolve("widget").resolve("SKILL.md");
        assertTrue(Files.exists(globalWidget),
                "promoted skill must land in global registry");
        assertTrue(Files.readString(globalWidget).contains("name: widget"));

        // syncRegistryToolRows wrote one row per command from the SKILL.md frontmatter
        var rows = SkillRegistryTool.findBySkill("widget").stream()
                .map(r -> r.toolName).sorted().toList();
        assertEquals(List.of("echo", "ls"), rows,
                "syncRegistryToolRows must mirror the commands frontmatter");

        // Cleanup so SkillRegistryTool.findBySkill("widget") doesn't leak into other tests
        SkillRegistryTool.deleteBySkill("widget");
    }

    @Test
    void promotingASkillThatDeclaresNoNameRegistersItsCommandsUnderItsFolder() throws Exception {
        var agent = createAgent("promote-e2e-nameless");
        installSkillCreatorWorkspace(agent);
        var workspaceWidget = AgentService.workspacePath(agent.name).resolve("skills").resolve("widget");
        writeNamelessSkillMd(workspaceWidget, "1.2.0", "echo", "ls");
        SkillLoader.clearCache();
        try {
            assertNotNull(waitForEvent("skill.promoted",
                    () -> SkillPromotionService.promoteInBackground(workspaceWidget, "widget", agent.id),
                    Duration.ofSeconds(5)), "must publish skill.promoted");

            assertEquals(List.of("echo", "ls"),
                    SkillRegistryTool.findBySkill("widget").stream().map(r -> r.toolName).sorted().toList());
        } finally {
            SkillRegistryTool.deleteBySkill("widget");
        }
    }

    /**
     * Same flow as above but on a re-promotion: global already has the skill,
     * workspace is at a higher version. Covers the {@code replacing=true} branch
     * of writeToGlobalRegistry / atomicSwap.
     */
    @Test
    void promoteReplacesExistingGlobalSkill() throws Exception {
        var agent = createAgent("promote-e2e-replace");
        installSkillCreatorWorkspace(agent);
        SkillLoader.clearCache();

        // Pre-existing global skill at 1.0.0
        var globalWidget = globalSkillsDir.resolve("widget");
        writeSkillMd(globalWidget, "widget", "1.0.0");

        // Workspace at 2.0.0 — newer, no downgrade, hashes differ
        var workspaceWidget = AgentService.workspacePath(agent.name)
                .resolve("skills").resolve("widget");
        writeSkillMd(workspaceWidget, "widget", "2.0.0", "echo");

        var payload = waitForEvent("skill.promoted",
                () -> SkillPromotionService.promoteInBackground(workspaceWidget, "widget", agent.id),
                Duration.ofSeconds(5));
        assertNotNull(payload, "publishes skill.promoted on replacement");
        assertTrue(payload.contains("\"replaced\":true"), "second promotion replaces: " + payload);

        // New version landed in global
        assertEquals("2.0.0", skillVersion(Files.readString(globalWidget.resolve("SKILL.md"))),
                "global must carry the new version after replace");

        // Cleanup
        SkillRegistryTool.deleteBySkill("widget");
    }

    /** A workspace skill's credentials/ is declared and left behind: no value of it reaches the library (JF-410). */
    @Test
    void promoteDeclaresAWorkspacesCredentialsAndLeavesTheirValuesBehind() throws Exception {
        var agent = createAgent("promote-e2e-credentials");
        installSkillCreatorWorkspace(agent);
        SkillLoader.clearCache();

        var workspaceWidget = AgentService.workspacePath(agent.name)
                .resolve("skills").resolve("widget");
        writeSkillMd(workspaceWidget, "widget", "1.0.0");
        Files.writeString(workspaceWidget.resolve("SKILL.md"), "\nRead [the notes](docs/notes.md).\n",
                StandardOpenOption.APPEND);
        Files.createDirectories(workspaceWidget.resolve("docs"));
        Files.writeString(workspaceWidget.resolve("docs/notes.md"), "Notes.\n");
        var credsDir = workspaceWidget.resolve("credentials");
        Files.createDirectories(credsDir);
        Files.writeString(credsDir.resolve("config.json"),
                "{\"apiKey\": \"sk-leak-me\", \"baseUrl\": \"https://example.com\"}");

        var payload = waitForEvent("skill.promoted",
                () -> SkillPromotionService.promoteInBackground(workspaceWidget, "widget", agent.id),
                Duration.ofSeconds(5));
        assertNotNull(payload);

        var event = JsonParser.parseString(payload.strip().substring("data: ".length()))
                .getAsJsonObject().getAsJsonObject("data");
        var conversion = event.getAsJsonObject("conversion");
        assertEquals("[{\"name\":\"API_KEY\",\"kind\":\"secret\",\"origin\":\"credentials/config.json (apiKey)\"},"
                + "{\"name\":\"BASE_URL\",\"kind\":\"setting\",\"origin\":\"credentials/config.json (baseUrl)\"}]",
                conversion.get("declared").toString());
        assertTrue(event.get("heldByAgents").getAsBoolean(), "the promoting agent holds it");
        assertEquals(agent.name, event.get("promotedFrom").getAsString());
        assertFalse(payload.contains("sk-leak-me"), "no value reaches the notification");
        assertEquals("[{\"from\":\"docs/notes.md\",\"to\":\"references/notes.md\",\"files\":1,\"linkUpdated\":true,"
                + "\"note\":null}]", conversion.get("moved").toString());
        var global = globalSkillsDir.resolve("widget");
        assertEquals(List.of("SKILL.md", "references/notes.md"), relativeFiles(global));
        assertEquals("Notes.\n", Files.readString(global.resolve("references/notes.md")));
        assertEquals("""
                        # widget

                        Read [the notes](references/notes.md).

                        ## Secrets

                        The operator adds these in this skill's Secrets panel on the agent that uses it. An agent cannot.

                        ```secrets
                        API_KEY=   # From credentials/config.json (apiKey)
                        setting BASE_URL=   # From credentials/config.json (baseUrl)
                        ```
                        """,
                SkillLoader.splitFrontmatter(Files.readString(global.resolve("SKILL.md"))).body());
        assertEquals(List.of("API_KEY"),
                SkillSecrets.declared(global).stream().map(SkillSecrets.Declared::name).toList());
        assertEquals(List.of("BASE_URL"),
                SkillSecrets.declaredSettings(global).stream().map(SkillSecrets.DeclaredSetting::name).toList());
        assertTrue(Files.exists(credsDir.resolve("config.json")), "the agent's own copy keeps its values");

        SkillRegistryTool.deleteBySkill("widget");
    }

    /**
     * The ticket's third criterion for promotion: no value from a credentials file reaches a log line or an event. Every
     * event logged while it runs, on any thread, is read; an address and a password of plain words pass the redactor,
     * so a leak would show.
     */
    @Test
    void promotionLogsNoValueTheWorkspacesCredentialsHeld() throws Exception {
        var agent = createAgent("promote-e2e-quiet");
        installSkillCreatorWorkspace(agent);
        SkillLoader.clearCache();
        var workspaceSkill = AgentService.workspacePath(agent.name).resolve("skills").resolve("quietledger");
        writeSkillMd(workspaceSkill, "quietledger", "1.0.0");
        Files.createDirectories(workspaceSkill.resolve("credentials"));
        Files.writeString(workspaceSkill.resolve("credentials/config.json"),
                "{\"ledger_password\": \"correcthorsebatterystaple\", \"ledger_email\": \"books@ledger-example.com\"}");
        var values = List.of("correcthorsebatterystaple", "books@ledger-example.com");
        BiPredicate<Captured, String> holds =
                (e, text) -> e.message().contains(text) || Objects.toString(e.details()).contains(text);

        var payload = new AtomicReference<String>();
        var logged = EventLogger.captureMatchingForTest(
                e -> holds.test(e, "'quietledger'") || values.stream().anyMatch(v -> holds.test(e, v)),
                _ -> {
                    try {
                        payload.set(waitForEvent("skill.promoted",
                                () -> SkillPromotionService.promoteInBackground(workspaceSkill, "quietledger", agent.id),
                                Duration.ofSeconds(5)));
                    } catch (InterruptedException e) {
                        // Not re-interrupted: this thread goes on to touch H2, which an interrupt closes.
                        throw new IllegalStateException(e);
                    }
                });

        assertNotNull(payload.get());
        assertTrue(logged.stream().anyMatch(e -> e.message().equals("Promotion of 'quietledger' completed (created)")),
                "the promotion's own events were read: " + logged);
        assertEquals(List.of(), logged.stream().filter(e -> values.stream().anyMatch(v -> holds.test(e, v))).toList());
        assertFalse(values.stream().anyMatch(payload.get()::contains), "no value reaches the notification: " + payload.get());
        SkillRegistryTool.deleteBySkill("quietledger");
    }

    /** A picture at a workspace skill's root is used as it is, so it moves to tools/, unchanged (JF-410). */
    @Test
    void promoteMovesARootPictureToTools() throws Exception {
        var agent = createAgent("promote-e2e-binary");
        installSkillCreatorWorkspace(agent);
        SkillLoader.clearCache();

        var workspaceWidget = AgentService.workspacePath(agent.name)
                .resolve("skills").resolve("widget");
        writeSkillMd(workspaceWidget, "widget", "1.0.0");
        var png = new byte[]{(byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A};
        Files.write(workspaceWidget.resolve("icon.png"), png);

        var payload = waitForEvent("skill.promoted",
                () -> SkillPromotionService.promoteInBackground(workspaceWidget, "widget", agent.id),
                Duration.ofSeconds(5));
        assertNotNull(payload);

        var global = globalSkillsDir.resolve("widget");
        assertEquals(List.of("SKILL.md", "tools/icon.png"), relativeFiles(global));
        assertArrayEquals(png, Files.readAllBytes(global.resolve("tools/icon.png")));

        SkillRegistryTool.deleteBySkill("widget");
    }

    /**
     * End-to-end happy path but with a main agent present whose
     * {@code modelProvider} isn't registered (no API key). Covers the
     * second {@code SkillSanitizer.sanitize} skip branch where
     * {@code provider == null} after the main-agent fallback. The downstream
     * writeToGlobalRegistry still runs, so the promotion succeeds.
     */
    @Test
    void promoteSkipsLlmWhenMainAgentProviderUnregistered() throws Exception {
        // Main agent exists, but provider isn't in the registry — sanitize
        // pipeline falls through and inputs pass unchanged.
        AgentService.create(Agent.MAIN_AGENT_NAME, "no-such-provider-xyz", "no-such-model");
        seededAgentNames.add(Agent.MAIN_AGENT_NAME);
        ProviderRegistry.refresh();

        var agent = createAgent("promote-e2e-main-no-provider");
        installSkillCreatorWorkspace(agent);
        SkillLoader.clearCache();

        var workspaceSkillDir = AgentService.workspacePath(agent.name)
                .resolve("skills").resolve("widget");
        writeSkillMd(workspaceSkillDir, "widget", "1.0.0");

        var payload = waitForEvent("skill.promoted",
                () -> SkillPromotionService.promoteInBackground(workspaceSkillDir, "widget", agent.id),
                Duration.ofSeconds(5));
        assertNotNull(payload, "promotion still succeeds when sanitize is skipped");
        assertTrue(Files.exists(globalSkillsDir.resolve("widget").resolve("SKILL.md")));

        SkillRegistryTool.deleteBySkill("widget");
    }

    @Test
    void buildBatchesBySizeFitsEverythingInOneBatchWhenUnderLimit() throws Exception {
        var input = new LinkedHashMap<String, String>();
        input.put("a.md", "short");      // 5 chars × 2 = 10 bytes (estimate)
        input.put("b.md", "also short"); // 10 chars × 2 = 20 bytes
        var result = invokeBuildBatchesBySize(input, 1000);
        assertEquals(1, result.size(), "everything fits in one batch");
        assertEquals(2, result.getFirst().size());
    }

    @Test
    void buildBatchesBySizeSplitsAcrossBatchesWhenOverLimit() throws Exception {
        // Each entry is ~200 bytes (100 chars × 2). maxBatchBytes=250 forces
        // each entry into its own batch — accumulation > 250 between entries.
        var input = new LinkedHashMap<String, String>();
        input.put("a.md", "x".repeat(100));
        input.put("b.md", "y".repeat(100));
        input.put("c.md", "z".repeat(100));
        var result = invokeBuildBatchesBySize(input, 250);
        // First entry alone (200B) fits, second triggers a new batch (400B
        // would exceed 250), etc.
        assertTrue(result.size() >= 2,
                "size cap must split into multiple batches: got " + result.size() + " batches");
    }

    @Test
    void buildBatchesBySizeSendsAlwaysAlongWhenSingleEntryExceedsLimit() throws Exception {
        // An entry larger than maxBatchBytes is sent alone (the controller
        // can't split inside a single file). currentBatch is initially
        // empty, so the "isEmpty + over limit" guard doesn't trigger — the
        // entry just lands in the first batch by itself.
        var input = new LinkedHashMap<String, String>();
        input.put("huge.md", "x".repeat(5000)); // 10_000 bytes
        var result = invokeBuildBatchesBySize(input, 100); // limit way smaller
        assertEquals(1, result.size(), "single oversize entry yields one batch");
        assertEquals(1, result.getFirst().size());
    }

    @Test
    void buildBatchesBySizeReturnsEmptyForEmptyInput() throws Exception {
        var input = new LinkedHashMap<String, String>();
        var result = invokeBuildBatchesBySize(input, 1000);
        assertTrue(result.isEmpty(), "empty input → no batches");
    }

    @SuppressWarnings("unchecked")
    private List<List<Entry<String, String>>>
            invokeBuildBatchesBySize(LinkedHashMap<String, String> input, int max)
            throws Exception {
        // JCLAW-727: the size-batching helper moved into SkillSanitizer with the
        // rest of the LLM sanitizer pass; reflect there now.
        var m = SkillSanitizer.class.getDeclaredMethod(
                "buildBatchesBySize", LinkedHashMap.class, int.class);
        m.setAccessible(true);
        return (List<List<Entry<String, String>>>)
                m.invoke(null, input, max);
    }

    @Test
    void validateToolRequirementsFailsWhenAgentDisabledTheRequiredTool() throws Exception {
        // The skill declares a real, registered tool (filesystem), but the
        // agent has explicitly disabled it via AgentToolConfig. Exercises the
        // "disabled" arm of validateToolRequirements that the existing
        // unknown-tool test doesn't reach.
        var agent = createAgent("vtool-disabled");
        var dir = globalSkillsDir.resolve("needs-disabled");
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("SKILL.md"), """
                ---
                name: needs-disabled
                description: depends on a tool the agent has disabled
                version: 1.0.0
                tools: [filesystem]
                ---
                # body
                """);
        SkillLoader.clearCache();

        Tx.run(() -> {
            var cfg = new AgentToolConfig();
            cfg.agent = agent;
            cfg.toolName = "filesystem";
            cfg.enabled = false;
            cfg.save();
            return null;
        });

        var result = SkillPromotionService.validateToolRequirements(agent, "needs-disabled");
        assertFalse(result.ok(),
                "disabled-tool dependency must fail validation");
        assertTrue(result.message().contains("disabled"),
                "error message must call out the disabled list: " + result.message());
    }

    // ==================== version stamping (write path) ====================

    @Test
    void stampSkillVersionInjects1_0_0ForNewSkill() {
        // The reported bug: a conformed/imported SKILL.md omits version:, so the
        // write path must stamp INITIAL 1.0.0 — otherwise it reads back as 0.0.0.
        var payload = new LinkedHashMap<String, String>();
        payload.put("SKILL.md", "---\nname: humanizer\ndescription: d\n---\n# Body");
        var target = globalSkillsDir.resolve("humanizer"); // no prior SKILL.md

        SkillPromotionService.stampSkillVersion(payload, target);

        assertEquals("1.0.0", skillVersion(payload.get("SKILL.md")),
                "new skill without version: must be stamped 1.0.0, got:\n" + payload.get("SKILL.md"));
    }

    @Test
    void stampSkillVersionPatchBumpsOnMaterialRepublish() throws Exception {
        var target = globalSkillsDir.resolve("humanizer");
        writeSkillMd(target, "humanizer", "1.4.2"); // existing global skill at 1.4.2

        var payload = new LinkedHashMap<String, String>();
        payload.put("SKILL.md", "---\nname: humanizer\ndescription: changed\n---\n# New body");
        SkillPromotionService.stampSkillVersion(payload, target);

        assertEquals("1.4.3", skillVersion(payload.get("SKILL.md")),
                "material re-publish must auto patch-bump 1.4.2 -> 1.4.3, got:\n" + payload.get("SKILL.md"));
    }

    @Test
    void stampSkillVersionNoopWhenNoSkillMd() {
        var payload = new LinkedHashMap<String, String>();
        payload.put("notes.md", "no frontmatter here");

        SkillPromotionService.stampSkillVersion(payload, globalSkillsDir.resolve("x"));

        assertFalse(payload.containsKey("SKILL.md"), "must not fabricate a SKILL.md");
        assertEquals("no frontmatter here", payload.get("notes.md"), "other files untouched");
    }

    // Anthropic's skills ship LICENSE.txt, a scripts/ folder and fonts: the license becomes Markdown, the fonts are used
    // as they are, so they go to tools/ with the scripts (JF-410).
    @Test
    void aPublishedSkillTakesTheVaultLayoutWithItsFilesUnchanged() throws Exception {
        var staged = Files.createTempDirectory("skill-import-layout-");
        try {
            Files.writeString(staged.resolve("SKILL.md"),
                    "---\nname: layout-probe\ndescription: d\nmetadata:\n  jclaw-tools: \"\"\n  jclaw-commands: wacli\n---\n# Body\n");
            Files.writeString(staged.resolve("LICENSE.txt"), "Apache License, Version 2.0\n");
            Files.createDirectories(staged.resolve("scripts"));
            Files.writeString(staged.resolve("scripts/requirements.txt"), "pypdf==5.1.0\n");
            Files.createDirectories(staged.resolve("canvas-fonts"));
            Files.write(staged.resolve("canvas-fonts/Arsenal-Regular.ttf"), new byte[]{0, 1, 0, 0, 9});
            Files.createDirectories(staged.resolve("tools"));
            Files.write(staged.resolve("tools/wacli"), new byte[]{0x7F, 'E', 'L', 'F', 2});

            assertTrue(SkillPromotionService.publishToGlobal(staged, "layout-probe"));

            var global = globalSkillsDir.resolve("layout-probe");
            assertEquals(List.of("SKILL.md", "references/LICENSE.md", "tools/canvas-fonts/Arsenal-Regular.ttf",
                    "tools/requirements.txt", "tools/wacli"), relativeFiles(global));
            assertEquals("Apache License, Version 2.0\n", Files.readString(global.resolve("references/LICENSE.md")));
            assertEquals("pypdf==5.1.0\n", Files.readString(global.resolve("tools/requirements.txt")));
            assertArrayEquals(new byte[]{0, 1, 0, 0, 9},
                    Files.readAllBytes(global.resolve("tools/canvas-fonts/Arsenal-Regular.ttf")));
            assertEquals(List.of("wacli"),
                    SkillRegistryTool.findBySkill("layout-probe").stream().map(r -> r.toolName).toList());
        } finally {
            SkillPromotionService.deleteRecursive(staged);
            SkillRegistryTool.deleteBySkill("layout-probe");
        }
    }

    /**
     * A skill the converter fails on is refused before anything reaches the registry, the refusal naming conversion as
     * its cause; the log and the skill.promote_failed notification name the failure by its type alone, since a
     * parser's message can quote the value it failed on.
     */
    @Test
    void aSkillTheConverterFailsOnIsRefusedNamingTheFailuresTypeAlone() throws Exception {
        var staged = Files.createTempDirectory("skill-convert-fails-");
        var marker = "hunter2-promote";
        try {
            Files.writeString(staged.resolve("SKILL.md"), "---\nname: convert-fails\ndescription: d\n---\n# Body\n");
            SkillVaultConverter.setFileReadHookForTest(_ -> {
                throw new IllegalStateException("For input string: \"" + marker + "\"");
            });
            var published = new AtomicReference<SkillPromotionService.Published>();
            var events = new ArrayList<EventLogger.Captured>();

            var payload = waitForEvent("skill.promote_failed", () -> events.addAll(EventLogger.captureForTest(
                    () -> published.set(SkillPromotionService.publish(staged, "convert-fails", null)))),
                    Duration.ofSeconds(5));

            assertEquals(new SkillPromotionService.Published.Refused(SkillPromotionService.Refusal.CONVERSION),
                    published.get());
            assertEquals(List.of(new EventLogger.Captured("ERROR", "skills", null, null,
                    "Failed to convert skill files: IllegalStateException", null)), events);
            assertNotNull(payload);
            assertEquals(JsonParser.parseString("{\"skillName\": \"convert-fails\","
                            + " \"error\": \"Could not convert the skill's files to the vault format.\"}"),
                    JsonParser.parseString(payload.substring("data: ".length()))
                            .getAsJsonObject().get("data"));
            assertFalse(payload.contains(marker), payload);
            assertFalse(Files.exists(globalSkillsDir.resolve("convert-fails")));
        } finally {
            SkillVaultConverter.setFileReadHookForTest(null);
            SkillPromotionService.deleteRecursive(staged);
        }
    }

    @Test
    void anAgentsValuesFileIsDeclaredAndItsValueNeverReachesTheRegistry() throws Exception {
        var staged = Files.createTempDirectory("skill-promote-layout-");
        try {
            Files.writeString(staged.resolve("SKILL.md"), "---\nname: sorted-probe\ndescription: d\n---\n# Body\n");
            Files.writeString(staged.resolve("config.json"), "{\"apiKey\": \"sk-live-1234567890abcdefghij\"}");
            Files.createDirectories(staged.resolve("bin"));
            Files.write(staged.resolve("bin/helper"), new byte[]{0x7F, 'E', 'L', 'F', 2});

            assertTrue(SkillPromotionService.publishToGlobal(staged, "sorted-probe"));

            var global = globalSkillsDir.resolve("sorted-probe");
            assertEquals(List.of("SKILL.md", "tools/helper"), relativeFiles(global));
            var skillMd = Files.readString(global.resolve("SKILL.md"));
            assertFalse(skillMd.contains("sk-live-1234567890abcdefghij"));
            assertEquals(List.of("API_KEY"),
                    SkillSecrets.declared(global).stream().map(SkillSecrets.Declared::name).toList());
            assertEquals("From config.json (apiKey)", SkillSecrets.declared(global).getFirst().description());
        } finally {
            SkillPromotionService.deleteRecursive(staged);
            SkillRegistryTool.deleteBySkill("sorted-probe");
        }
    }

    /** A password of plain words is no key by its shape, but a values file holding one is still left behind. */
    @Test
    void aValuesFileOfPlainWordsNeverReachesTheRegistry() throws Exception {
        var staged = Files.createTempDirectory("skill-promote-words-");
        try {
            Files.writeString(staged.resolve("SKILL.md"), "---\nname: words-probe\ndescription: d\n---\n# Body\n");
            Files.writeString(staged.resolve(".env"), "DB_PASSWORD=correcthorsebatterystaple\n");
            Files.writeString(staged.resolve("config.json"), "{\"password\": \"open sesame 42\"}");

            assertTrue(SkillPromotionService.publishToGlobal(staged, "words-probe"));

            var global = globalSkillsDir.resolve("words-probe");
            assertEquals(List.of("SKILL.md"), relativeFiles(global));
            var skillMd = Files.readString(global.resolve("SKILL.md"));
            assertFalse(skillMd.contains("correcthorsebatterystaple"), skillMd);
            assertFalse(skillMd.contains("open sesame"), skillMd);
            assertEquals(List.of("DB_PASSWORD", "PASSWORD"),
                    SkillSecrets.declared(global).stream().map(SkillSecrets.Declared::name).toList());
        } finally {
            SkillPromotionService.deleteRecursive(staged);
            SkillRegistryTool.deleteBySkill("words-probe");
        }
    }

    /** A command whose key the converter replaced keeps its executable bit in the library, so an agent's copy runs. */
    @Test
    void aCommandWhoseKeyWasReplacedStaysExecutableInTheRegistry() throws Exception {
        var staged = Files.createTempDirectory("skill-promote-exec-");
        try {
            Files.writeString(staged.resolve("SKILL.md"), "---\nname: exec-probe\ndescription: d\n---\n# Body\n");
            Files.createDirectories(staged.resolve("tools"));
            var deploy = staged.resolve("tools/deploy");
            Files.writeString(deploy, "#!/bin/sh\nexport GITHUB_TOKEN=ghp_0123456789abcdefghijABCDEFGHIJ0123\ngh release list\n");
            Files.setPosixFilePermissions(deploy, PosixFilePermissions.fromString("rwxr-x---"));

            assertTrue(SkillPromotionService.publishToGlobal(staged, "exec-probe"));

            var copy = globalSkillsDir.resolve("exec-probe/tools/deploy");
            assertEquals("#!/bin/sh\nexport GITHUB_TOKEN=$GITHUB_TOKEN\ngh release list\n", Files.readString(copy));
            assertEquals("rwxr-x---",
                    PosixFilePermissions.toString(Files.getPosixFilePermissions(copy)));
        } finally {
            SkillPromotionService.deleteRecursive(staged);
            SkillRegistryTool.deleteBySkill("exec-probe");
        }
    }

    private static List<String> relativeFiles(Path dir) throws Exception {
        try (var walk = Files.walk(dir)) {
            return walk.filter(Files::isRegularFile).map(f -> dir.relativize(f).toString().replace('\\', '/')).sorted().toList();
        }
    }

    private static String skillVersion(String skillMd) {
        return SkillLoader.parseSkillContent(skillMd, null).version();
    }
}
