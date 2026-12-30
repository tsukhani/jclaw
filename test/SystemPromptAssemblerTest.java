import agents.AgentRunner;
import agents.CurrentTimeInjector;
import agents.SkillLoader;
import agents.SkillLoader.SkillAccess;
import agents.SystemPromptAssembler;
import agents.ToolRegistry;
import memory.MemoryStore;
import models.Agent;
import models.AgentToolConfig;
import models.Conversation;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.Play;
import play.test.Fixtures;
import services.AgentService;
import services.ConfigService;
import services.ConversationService;
import services.LoadTestRunner;
import services.WorkspaceFiles;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Set;

/**
 * Service-layer tests for {@link SystemPromptAssembler}, focused on the
 * cacheable-prefix invariant and the JCLAW-128 prompt-cache boundary
 * placement that depends on it.
 *
 * <p>Coverage breakdown:
 * <ul>
 *   <li>Workspace file order — SOUL → IDENTITY → USER → BOOTSTRAP → AGENT.</li>
 *   <li>Cache boundary marker — present once, follows the stable prefix, and
 *       {@code breakdown()} reports prefix/suffix sizes consistent with that
 *       placement and says where recalled memories go instead (JF-152).</li>
 *   <li>Skills XML — emitted when the agent has at least one skill on disk,
 *       absent otherwise.</li>
 *   <li>Channel guidance — Web, Telegram, and Voice sections render their
 *       distinctive bodies; Slack/WhatsApp/null/unknown skip the section entirely.</li>
 *   <li>Blank file handling — a blank workspace markdown file silently drops
 *       from the output instead of injecting an empty section.</li>
 * </ul>
 */
class SystemPromptAssemblerTest extends TransactionalUnitTest {

    @BeforeEach
    void setup() {
        Fixtures.deleteDatabase();
        ConfigService.clearCache();
    }

    // ── JCLAW-532: recall ranking uses real relevance, not rank position ──

    private static MemoryStore.MemoryEntry entry(String id, double importance, double relevance) {
        return new MemoryStore.MemoryEntry(id, "1", "text-" + id, "fact",
                importance, Instant.EPOCH, relevance);
    }

    @Test
    void aSubagentReadsNoOwnerFilesOnceItsRootTurnsServiceDuringTheRun() {
        var held = SeparateTx.run(() -> {
            var sub = AgentService.create("turned-service-sub", "openrouter", "gpt-4.1");
            sub.parentAgent = AgentService.create("turned-service-root", "openrouter", "gpt-4.1");
            sub.save();
            return sub;
        });
        assertTrue(SeparateTx.run(() -> WorkspaceFiles.personaFiles(held)).contains("USER.md"));

        SeparateTx.run(() -> {
            Agent root = Agent.findById(held.parentAgent.id);
            root.serviceAgent = true;
            root.save();
        });

        assertFalse(held.parentAgent.serviceAgent, "the run still holds the root as it started");
        assertEquals(List.of("SOUL.md", "IDENTITY.md", "AGENT.md"),
                SeparateTx.run(() -> WorkspaceFiles.personaFiles(held)));
    }

    @Test
    void rankRecallRanksByRealRelevanceNotImportance() {
        // A strongly-matching low-importance memory must beat a weakly-matching
        // high-importance one. Weights 0.7 relevance / 0.3 importance:
        //   strong = 0.7*1.0 + 0.3*0.2 = 0.76
        //   weak   = 0.7*0.3 + 0.3*1.0 = 0.51
        // The pre-fix code derived relevance from list position, so a weak hit at
        // index 0/1 got ~0.9-1.0 and its importance weight could win.
        var strong = entry("strong", 0.2, 1.0);
        var weak = entry("weak", 1.0, 0.3);
        var ranked = SystemPromptAssembler.rankRecall(
                List.of(weak, strong), Set.of(), 0.7, 0.3, 10);
        assertEquals(List.of("strong", "weak"),
                ranked.stream().map(MemoryStore.MemoryEntry::id).toList());
    }

    @Test
    void rankRecallExcludesCoreIdsAndHonorsLimit() {
        var a = entry("a", 0.5, 1.0);
        var b = entry("b", 0.5, 0.8);
        var c = entry("c", 0.5, 0.6);
        // "a" is already shown as a core memory -> excluded; limit caps to one.
        var ranked = SystemPromptAssembler.rankRecall(
                List.of(a, b, c), Set.of("a"), 0.7, 0.3, 1);
        assertEquals(List.of("b"),
                ranked.stream().map(MemoryStore.MemoryEntry::id).toList());
    }

    private Agent newAgent(String name) {
        // AgentService.create seeds the workspace + the five .md files.
        return AgentService.create(name, "openrouter", "gpt-4.1");
    }

    // Through JClaw, as the operator's save is, so the file is approved and the prompt carries it (JF-136).
    private void writeWorkspaceFile(String agentName, String filename, String content) {
        AgentService.writeWorkspaceFile(agentName, filename, content);
    }

    // =====================
    // Workspace file order: SOUL → IDENTITY → USER → BOOTSTRAP → AGENT
    // =====================

    @Test
    void workspaceFilesAppearInDeclaredNarrativeOrder() {
        var agent = newAgent("spa-order-1");
        // Stamp each workspace file with a distinctive sentinel so we can read
        // their absolute positions back out of the assembled prompt.
        writeWorkspaceFile(agent.name, "SOUL.md", "MARKER_SOUL_5e8a");
        writeWorkspaceFile(agent.name, "IDENTITY.md", "MARKER_IDENTITY_5e8a");
        writeWorkspaceFile(agent.name, "USER.md", "MARKER_USER_5e8a");
        writeWorkspaceFile(agent.name, "BOOTSTRAP.md", "MARKER_BOOTSTRAP_5e8a");
        writeWorkspaceFile(agent.name, "AGENT.md", "MARKER_AGENT_5e8a");

        var prompt = SystemPromptAssembler.assemble(agent, null, null, "web").systemPrompt();

        int soul = prompt.indexOf("MARKER_SOUL_5e8a");
        int identity = prompt.indexOf("MARKER_IDENTITY_5e8a");
        int user = prompt.indexOf("MARKER_USER_5e8a");
        int bootstrap = prompt.indexOf("MARKER_BOOTSTRAP_5e8a");
        int agentMd = prompt.indexOf("MARKER_AGENT_5e8a");

        assertTrue(soul >= 0, "SOUL marker missing");
        assertTrue(identity > soul, "IDENTITY must follow SOUL");
        assertTrue(user > identity, "USER must follow IDENTITY");
        assertTrue(bootstrap > user, "BOOTSTRAP must follow USER");
        assertTrue(agentMd > bootstrap, "AGENT must follow BOOTSTRAP");
    }

    @Test
    void aServiceAgentsPromptLeavesOutOwnerFilesThatAreStillOnDisk() {
        var agent = AgentService.createServiceAgent("spa-service-leftover", "openrouter", "gpt-4.1", null, null);
        var child = AgentService.create("spa-service-leftover-child", "openrouter", "gpt-4.1", null, null, false, agent);
        // What a delete that failed leaves behind: the agent's type decides, not the directory.
        writeWorkspaceFile(agent.name, "USER.md", "MARKER_USER_SVC");
        writeWorkspaceFile(agent.name, "BOOTSTRAP.md", "MARKER_BOOTSTRAP_SVC");
        writeWorkspaceFile(agent.name, "AGENT.md", "MARKER_AGENT_SVC");

        // The subagent reads its root's workspace, so it must be held to its root's type.
        for (var reader : List.of(agent, child)) {
            var prompt = SystemPromptAssembler.assemble(reader, null, null, "web").systemPrompt();
            assertTrue(prompt.contains("MARKER_AGENT_SVC"), reader.name + " still gets AGENT.md");
            assertFalse(prompt.contains("MARKER_USER_SVC"), reader.name + " must not be shown a leftover USER.md");
            assertFalse(prompt.contains("MARKER_BOOTSTRAP_SVC"), reader.name + " must not be shown a leftover BOOTSTRAP.md");
        }
    }

    @Test
    void blankWorkspaceFileIsDroppedSilently() {
        var agent = newAgent("spa-blank-drop");
        writeWorkspaceFile(agent.name, "USER.md", "   \n  \n");
        writeWorkspaceFile(agent.name, "AGENT.md", "MARKER_AGENT_BD");

        var prompt = SystemPromptAssembler.assemble(agent, null, null, "web").systemPrompt();
        // AGENT.md content still appears; the blank USER.md leaves no trace.
        assertTrue(prompt.contains("MARKER_AGENT_BD"));
        // No stray blank lines that could only come from USER.md being emitted —
        // the appendSection guard is what we're really pinning here.
        assertFalse(prompt.contains("\n\n\n\n\n"),
                "blank file should not introduce stacked empty paragraphs");
    }

    // =====================
    // Cache boundary marker placement
    // =====================

    @Test
    void cacheBoundaryMarkerAppearsExactlyOnce() {
        var agent = newAgent("spa-cache-once");
        var prompt = SystemPromptAssembler.assemble(agent, null, null, "web").systemPrompt();
        int first = prompt.indexOf(SystemPromptAssembler.CACHE_BOUNDARY_MARKER);
        int last = prompt.lastIndexOf(SystemPromptAssembler.CACHE_BOUNDARY_MARKER);
        assertTrue(first >= 0, "marker must be present in the assembled prompt");
        assertEquals(first, last,
                "the cache boundary marker must appear exactly once");
    }

    @Test
    void cacheBoundaryFollowsTheEnvironmentSection() {
        // Environment is the last section in the cacheable prefix. This pin enforces
        // the JCLAW-128 ordering invariant the prompt cache relies on.
        var agent = newAgent("spa-boundary-sandwich");
        var prompt = SystemPromptAssembler.assemble(agent, "tell me about cats", null, "web").systemPrompt();

        int env = prompt.indexOf("## Environment");
        int marker = prompt.indexOf(SystemPromptAssembler.CACHE_BOUNDARY_MARKER);
        assertTrue(env >= 0, "environment header missing");
        assertTrue(marker > env,
                "cache boundary marker must come after the environment section");
    }

    @Test
    void environmentNamesTheConversationsEffectiveModelOverTheAgentDefault() {
        // JCLAW-1198: a conversation on an overridden model must be told so, or it
        // introduces itself as the agent's default and researches the wrong model.
        var agent = newAgent("spa-env-override");
        var conv = new Conversation();
        conv.modelProviderOverride = "ollama-cloud";
        conv.modelIdOverride = "deepseek-v4-flash";
        var prompt = SystemPromptAssembler.assemble(agent, null, null, "web", null, conv).systemPrompt();

        assertTrue(prompt.contains("- Model: deepseek-v4-flash\n- Provider: ollama-cloud\n"), prompt);
        assertFalse(prompt.contains("- Model: gpt-4.1\n"), "the agent default must not leak into an overridden turn");
    }

    @Test
    void environmentNamesTheAgentDefaultWithoutAConversationOrAnOverride() {
        var agent = newAgent("spa-env-default");
        var expected = "- Model: gpt-4.1\n- Provider: openrouter\n";
        assertTrue(SystemPromptAssembler.assemble(agent, null, null, "web").systemPrompt().contains(expected),
                "no conversation: the agent default");
        assertTrue(SystemPromptAssembler.assemble(agent, null, null, "web", null, new Conversation()).systemPrompt()
                .contains(expected), "conversation without an override: the agent default");
    }

    @Test
    void aNonServiceAgentsPromptStillNamesTheModelAndProvider() {
        // JCLAW-1198: a conversation on an overridden model must be told which one it is.
        var agent = newAgent("spa-env-owner");
        var prompt = SystemPromptAssembler.assemble(agent, null, null, "web").systemPrompt();

        assertEquals("## Environment\n- Agent name: spa-env-owner\n- Agent ID: " + agent.id
                + "\n- Model: gpt-4.1\n- Provider: openrouter\n" + hostEnvironmentLines(),
                environmentBlock(prompt), prompt);
    }

    /** The provider's cache is keyed on the prefix, so a value of one chat's in it would make every new chat miss (JF-1751). */
    @Test
    void twoWebChatsOfOneAgentShareTheCachedPrefix() {
        var agent = newAgent("spa-shared-prefix");
        var first = cachedPrefix(agent, ConversationService.create(agent, "web", "admin"));
        var second = cachedPrefix(agent, ConversationService.create(agent, "web", "admin"));

        assertTrue(first.contains("## Environment"), first);
        assertEquals(first, second);
    }

    private static String cachedPrefix(Agent agent, Conversation conversation) {
        var prompt = SystemPromptAssembler.assemble(agent, null, null, "web", null, conversation).systemPrompt();
        return prompt.substring(0, prompt.indexOf(SystemPromptAssembler.CACHE_BOUNDARY_MARKER));
    }

    @Test
    void aServiceAgentsPromptDoesNotNameTheModelOrProvider() {
        // JF-1247: a service agent faces customers, who are not told the model or provider it runs on.
        var agent = AgentService.createServiceAgent("spa-env-service", "openrouter", "gpt-4.1", null, null);
        var expected = "## Environment\n- Agent name: spa-env-service\n- Agent ID: " + agent.id + "\n"
                + hostEnvironmentLines();
        var overridden = new Conversation();
        overridden.modelProviderOverride = "ollama-cloud";
        overridden.modelIdOverride = "deepseek-v4-flash";

        for (var prompt : List.of(
                SystemPromptAssembler.assemble(agent, null, null, "web").systemPrompt(),
                SystemPromptAssembler.assemble(agent, null, null, "web", null, overridden).systemPrompt())) {
            assertEquals(expected, environmentBlock(prompt), prompt);
            for (var id : List.of("gpt-4.1", "openrouter", "deepseek-v4-flash", "ollama-cloud")) {
                assertFalse(prompt.contains(id), "the prompt names " + id + ": " + prompt);
            }
        }
    }

    @Test
    void aServiceAgentsSubagentsPromptsDoNotNameTheModelOrProvider() {
        // JF-1252: a subagent's own flag is never set, so it is held to its root's type, as its workspace files are.
        var root = AgentService.createServiceAgent("spa-env-svc-root", "openrouter", "gpt-4.1", null, null);
        var child = AgentService.create("spa-env-svc-child", "openrouter", "gpt-4.1", null, null, false, root);
        var grandchild = AgentService.create("spa-env-svc-grandchild", "openrouter", "gpt-4.1", null, null, false, child);
        assertFalse(child.serviceAgent, "the subagent's own flag is not set, so it cannot be what decides");

        for (var subagent : List.of(child, grandchild)) {
            var prompt = SystemPromptAssembler.assemble(subagent, null, null, "web").systemPrompt();
            assertEquals("## Environment\n- Agent name: " + subagent.name + "\n- Agent ID: " + subagent.id + "\n"
                    + hostEnvironmentLines(), environmentBlock(prompt), prompt);
            for (var id : List.of("gpt-4.1", "openrouter")) {
                assertFalse(prompt.contains(id), subagent.name + "'s prompt names " + id + ": " + prompt);
            }
        }
    }

    @Test
    void aPersonalAgentsSubagentsPromptStillNamesTheModelAndProvider() {
        var root = newAgent("spa-env-own-root");
        var child = AgentService.create("spa-env-own-child", "openrouter", "gpt-4.1", null, null, false, root);
        var prompt = SystemPromptAssembler.assemble(child, null, null, "web").systemPrompt();

        assertEquals("## Environment\n- Agent name: spa-env-own-child\n- Agent ID: " + child.id
                + "\n- Model: gpt-4.1\n- Provider: openrouter\n" + hostEnvironmentLines(),
                environmentBlock(prompt), prompt);
    }

    private static String environmentBlock(String prompt) {
        var start = prompt.indexOf("## Environment\n");
        var runtime = prompt.indexOf("- Runtime: Java ", start);
        return prompt.substring(start, prompt.indexOf('\n', runtime) + 1);
    }

    // The lines that name the build and the host, which no test can write as a constant.
    @SuppressWarnings("java:S3457") // the prompt ends these lines in \n on every platform, where %n would write CRLF on Windows
    private static String hostEnvironmentLines() {
        return "- JClaw version: %s\n- Platform: %s (%s)\n- Runtime: Java %d\n".formatted(
                Play.configuration.getProperty("application.version", "unknown"),
                System.getProperty("os.name", "unknown").toLowerCase(),
                System.getProperty("os.arch", "unknown"),
                Runtime.version().feature());
    }

    @Test
    void retrievalDisciplineSitsInTheCacheablePrefix() {
        // The retrieval-calibration guidance is static, so it must stay above the
        // cache boundary — below it would churn the per-agent-day prefix cache.
        var agent = newAgent("spa-retrieval-discipline");
        var prompt = SystemPromptAssembler.assemble(agent, "tell me about cats", null, "web").systemPrompt();

        int retrieval = prompt.indexOf("## Retrieval Discipline");
        int marker = prompt.indexOf(SystemPromptAssembler.CACHE_BOUNDARY_MARKER);
        assertTrue(retrieval >= 0, "Retrieval Discipline header missing");
        assertTrue(marker > retrieval,
                "Retrieval Discipline must sit above the cache boundary (stable prefix)");
    }

    @Test
    void roleFramingPresentAndInTheCacheablePrefix() {
        // The harness/operator identity block is static, so it anchors the cacheable
        // prefix; its lead position (before the persona) is guaranteed by buildPrompt.
        var agent = newAgent("spa-role-framing");
        var prompt = SystemPromptAssembler.assemble(agent, "hello", null, "web").systemPrompt();

        int role = prompt.indexOf("## Your Role");
        int marker = prompt.indexOf(SystemPromptAssembler.CACHE_BOUNDARY_MARKER);
        assertTrue(role >= 0, "Your Role header missing");
        assertTrue(marker > role, "Your Role must sit above the cache boundary (stable prefix)");
        assertTrue(prompt.contains("single-operator automation harness"),
                "role block must name JClaw's single-operator harness identity");
    }

    @Test
    void breakdownReportsPrefixAndSuffixCharsAroundMarker() {
        var agent = newAgent("spa-breakdown-split");
        var bd = SystemPromptAssembler.breakdown(agent, null, "web");
        assertTrue(bd.cacheablePrefixChars() > 0,
                "non-empty cacheable prefix expected");
        assertTrue(bd.cacheablePrefixChars() < bd.totalChars(),
                "prefix must be a strict subset of total chars");
        assertEquals(SystemPromptAssembler.CACHE_BOUNDARY_MARKER,
                bd.cacheBoundaryMarker(),
                "breakdown must echo the canonical marker constant");
    }

    @Test
    void theBreakdownSaysWhereRecalledMemoriesGoAndCountsNoSectionForThem() {
        // JF-152: recall is not in the system prompt, so a section for it would describe bytes that are not there.
        var bd = SystemPromptAssembler.breakdown(newAgent("spa-breakdown-recall"), null, "web");

        assertEquals("Recalled memories are not part of the system prompt. Each turn sends them, with the current "
                + "date and time, in a message after the latest user message.", bd.recallPlacement());
        assertEquals("Cache Boundary", bd.sections().getLast().name(), "the boundary is the prompt's last section");
        assertEquals(List.of(), bd.sections().stream().filter(s -> s.name().contains("Memories")).toList());
        assertEquals(1, bd.variableSuffixChars(), "only the marker's line end follows the boundary");
    }

    // =====================
    // Current date/time (no longer part of the system prompt at all)
    // =====================

    @Test
    void currentTimeIsAbsentFromTheSystemPrompt() {
        var agent = newAgent("spa-current-time");
        var prompt = SystemPromptAssembler.assemble(agent, null, null, "web").systemPrompt();
        assertFalse(prompt.contains(CurrentTimeInjector.HEADING),
                "the clock changes every minute, and even below the cache boundary it sat "
                        + "ahead of the whole conversation history in the token stream — so a "
                        + "minute rollover re-processed every history token. It now rides the "
                        + "last user message; see CurrentTimeInjector.");
        assertFalse(prompt.contains("- Current date:"),
                "the cacheable Environment block must not carry the date either");
    }

    // =====================
    // Skills XML emission
    // =====================

    @Test
    void skillsXmlOmittedWhenAgentHasNoSkills() {
        var agent = newAgent("spa-skills-absent");
        // Fresh workspace has skills/ directory but no SKILL.md inside.
        var prompt = SystemPromptAssembler.assemble(agent, null, null, "web").systemPrompt();
        assertFalse(prompt.contains("<available_skills>"),
                "no skills means no <available_skills> XML block");
        assertFalse(prompt.contains("## Tool Catalog"),
                "tool catalog is gated on skills being present");
    }

    @Test
    void skillsXmlEmittedWhenAgentHasAtLeastOneSkill() throws Exception {
        var agent = newAgent("spa-skills-present");
        // Seed a minimal SKILL.md under skills/test-skill/. SkillLoader requires
        // YAML frontmatter with at least name + description; the body is freeform.
        var skillDir = AgentService.workspacePath(agent.name).resolve("skills").resolve("test-skill");
        Files.createDirectories(skillDir);
        Files.writeString(skillDir.resolve("SKILL.md"), """
                ---
                name: test-skill
                description: A skill seeded by SystemPromptAssemblerTest
                ---

                Pretend skill body for the assembler test.
                """);
        // SkillLoader caches per agent — reset so the freshly-seeded skill is
        // visible without waiting for the TTL.
        SkillLoader.clearCache();

        var prompt = SystemPromptAssembler.assemble(agent, null, null, "web").systemPrompt();
        assertTrue(prompt.contains("<available_skills>"),
                "<available_skills> must be emitted when at least one skill loads");
        assertTrue(prompt.contains("test-skill"),
                "skill name must appear in the rendered XML");
    }

    // =====================
    // JF-146: the skill-reading step follows the turn's tools
    // =====================

    private static final String SKILL_ENTRY_HEAD = """
              <skill>
                <name>reader-skill</name>
                <icon>🎯</icon>
                <description>A skill seeded for the reading-step tests</description>
            """;
    private static final String SKILL_LOCATION = "    <location>skills/reader-skill/SKILL.md</location>\n";

    private Agent agentWithSkill(String name) throws Exception {
        var agent = newAgent(name);
        var skillDir = AgentService.workspacePath(agent.name).resolve("skills").resolve("reader-skill");
        Files.createDirectories(skillDir);
        Files.writeString(skillDir.resolve("SKILL.md"), """
                ---
                name: reader-skill
                description: A skill seeded for the reading-step tests
                ---
                Body.
                """);
        SkillLoader.clearCache();
        return agent;
    }

    private static void setTool(Agent agent, String tool, boolean enabled) {
        var row = new AgentToolConfig();
        row.agent = agent;
        row.toolName = tool;
        row.enabled = enabled;
        row.save();
        ToolRegistry.invalidateDisabledToolsCache(agent);
    }

    /** The Skills section: the instructions through the end of the skills XML. */
    private static String skillsSection(String prompt) {
        var end = "</available_skills>";
        return prompt.substring(prompt.indexOf("## Skills (mandatory)"), prompt.indexOf(end) + end.length());
    }

    private static String expectedSkillsSection(SkillAccess access) {
        return SkillLoader.skillMatchingInstructions(access) + "\n<available_skills>\n" + SKILL_ENTRY_HEAD
                + (access.showsLocation() ? SKILL_LOCATION : "") + "  </skill>\n</available_skills>";
    }

    @Test
    void withFilesystemTheAgentReadsTheSkillAtItsLocation() throws Exception {
        var agent = agentWithSkill("spa-skill-access-fs");

        var prompt = SystemPromptAssembler.assemble(agent, null, null, "web").systemPrompt();

        assertEquals(expectedSkillsSection(SkillAccess.FILESYSTEM), skillsSection(prompt));
    }

    @Test
    void withSkillReadAndNoFilesystemTheAgentIsToldToCallSkillRead() throws Exception {
        var agent = agentWithSkill("spa-skill-access-read");
        setTool(agent, "filesystem", false);
        setTool(agent, "skill_read", true);

        var section = skillsSection(SystemPromptAssembler.assemble(agent, null, null, "web").systemPrompt());

        assertEquals(expectedSkillsSection(SkillAccess.SKILL_READ), section);
        assertTrue(section.contains("calling `skill_read` with the skill's <name>"), section);
        assertFalse(section.contains("<location>"), section);
        assertFalse(section.contains("filesystem"), section);
    }

    @Test
    void withNeitherToolTheAgentWorksFromTheDescriptions() throws Exception {
        var agent = agentWithSkill("spa-skill-access-none");
        setTool(agent, "filesystem", false);

        var section = skillsSection(SystemPromptAssembler.assemble(agent, null, null, "web").systemPrompt());

        assertEquals(expectedSkillsSection(SkillAccess.NONE), section);
        assertTrue(section.contains("You have no tool that opens a skill's SKILL.md"), section);
        assertFalse(section.contains("<location>"), section);
        assertFalse(section.contains("filesystem"), section);
        assertFalse(section.contains("skill_read"), section);
    }

    @Test
    void aTaskFenceNarrowsTheReadingStepButCannotGrantATool() throws Exception {
        var granted = agentWithSkill("spa-skill-access-fence");
        setTool(granted, "skill_read", true);
        var notGranted = agentWithSkill("spa-skill-access-fence-off");

        // fencedDisabled walks the registered tools, so it needs the canonical set, not an earlier class's stub.
        ToolRegistryFixture.withCanonicalTools(() -> {
            assertEquals(expectedSkillsSection(SkillAccess.FILESYSTEM),
                    fencedSkillsSection(granted, Set.of("filesystem", "skill_read")));
            assertEquals(expectedSkillsSection(SkillAccess.SKILL_READ),
                    fencedSkillsSection(granted, Set.of("skill_read")));
            assertEquals(expectedSkillsSection(SkillAccess.NONE),
                    fencedSkillsSection(granted, Set.of("web_fetch")));
            assertEquals(expectedSkillsSection(SkillAccess.NONE),
                    fencedSkillsSection(notGranted, Set.of("skill_read")),
                    "a task listing skill_read cannot turn it on for an agent that has it off");
        });
    }

    private static String fencedSkillsSection(Agent agent, Set<String> allowed) {
        var fence = ToolRegistry.fencedDisabled(agent, allowed);
        return skillsSection(SystemPromptAssembler.assemble(agent, null, fence, "web").systemPrompt());
    }

    @Test
    void theBreakdownSizesEachSkillAsThePromptWritesIt() throws Exception {
        var withLocation = agentWithSkill("spa-skill-access-bd-fs");
        var withoutLocation = agentWithSkill("spa-skill-access-bd-read");
        setTool(withoutLocation, "filesystem", false);
        setTool(withoutLocation, "skill_read", true);

        var full = SKILL_ENTRY_HEAD + SKILL_LOCATION + "  </skill>\n";
        var bare = SKILL_ENTRY_HEAD + "  </skill>\n";
        assertEquals(List.of(full.length()), SystemPromptAssembler.breakdown(withLocation, null, "web").skills()
                .stream().map(SystemPromptAssembler.PromptBreakdown.Entry::chars).toList());
        assertEquals(List.of(bare.length()), SystemPromptAssembler.breakdown(withoutLocation, null, "web").skills()
                .stream().map(SystemPromptAssembler.PromptBreakdown.Entry::chars).toList());
    }

    // =====================
    // Channel guidance
    // =====================

    @Test
    void telegramChannelInjectsTelegramGuidance() {
        var agent = newAgent("spa-channel-telegram");
        var prompt = SystemPromptAssembler.assemble(agent, null, null, "telegram").systemPrompt();
        assertTrue(prompt.contains("Channel Guidance (telegram)"),
                "telegram must produce a Channel Guidance header");
        // Distinctive Telegram-specific copy.
        assertTrue(prompt.contains("Telegram") || prompt.contains("telegram"),
                "guidance body should reference Telegram");
        assertTrue(prompt.contains("4000 characters") || prompt.contains("inline photos"),
                "guidance body should include Telegram-specific hints");
        assertFalse(prompt.contains("never a group chat"),
                "a Telegram chat can be a group, so its static guidance must not claim privacy");
        assertFalse(prompt.toLowerCase().contains("lewis"), "only web chat draws the lewis fence");
        assertFalse(prompt.contains("language hint structure"), "only web chat draws the structure fence");
        assertFalse(prompt.contains("language hint visual"), "only web chat draws the visual fence");
    }

    @Test
    void webChannelInjectsWebGuidance() {
        var agent = newAgent("spa-channel-web");
        var prompt = SystemPromptAssembler.assemble(agent, null, null, "web").systemPrompt();
        assertTrue(prompt.contains("Channel Guidance (web)"),
                "web must produce a Channel Guidance header");
        assertTrue(prompt.contains("admin chat UI") || prompt.contains("download chips"),
                "guidance body should include web-specific hints");
        assertTrue(prompt.contains("never a group chat: no one else can see it"),
                "web chat is one-to-one, so an AGENT.md group-chat rule must not read as applying to it");
        assertTrue(prompt.contains("language hint lewis"),
                "web guidance must teach the lewis fence the chat draws");
        assertTrue(prompt.contains("language hint structure"),
                "web guidance must teach the structure fence the chat draws in 3D");
        assertTrue(prompt.contains("language hint visual"),
                "web guidance must teach the visual fence while visual.enabled is absent");
    }

    @Test
    void visualParagraphLeavesTheWebPromptWhenTheKeyIsFalse() {
        var agent = newAgent("spa-channel-web-visual");
        for (var off : List.of("false", "FALSE")) {
            ConfigService.set(SystemPromptAssembler.VISUAL_ENABLED_KEY, off);
            var prompt = SystemPromptAssembler.assemble(agent, null, null, "web").systemPrompt();
            assertFalse(prompt.contains("language hint visual"), "visual.enabled=" + off + " must drop the paragraph");
            assertTrue(prompt.contains("language hint structure"), "the rest of the web guidance stays");
        }
        ConfigService.set(SystemPromptAssembler.VISUAL_ENABLED_KEY, "true");
        assertTrue(SystemPromptAssembler.assemble(agent, null, null, "web").systemPrompt()
                .contains("language hint visual"));
    }

    @Test
    void voiceChannelInjectsSpokenGuidanceNotWebGuidance() {
        // JCLAW-797: a voice turn is tagged "voice" (its history still lives on
        // the shared "web" conversation). The prompt must tell the model it's in
        // a spoken exchange — not hand it the web-UI markdown guidance, which is
        // what made the model claim it "can't hear" the user.
        var agent = newAgent("spa-channel-voice");
        var prompt = SystemPromptAssembler.assemble(agent, null, null, "voice").systemPrompt();
        assertTrue(prompt.contains("Channel Guidance (voice)"),
                "voice must produce a Channel Guidance header");
        assertTrue(prompt.contains("live voice conversation")
                        && prompt.contains("text-to-speech"),
                "guidance body should describe the spoken STT/TTS surface");
        assertTrue(prompt.contains("never tell them you lack audio"),
                "guidance must forbid the 'I can't hear you' failure mode");
        assertTrue(prompt.contains("private and one-to-one, never a group chat"),
                "a voice session is one-to-one, so a group-chat rule must not read as applying to it");
        assertFalse(prompt.contains("admin chat UI"),
                "voice must NOT get the web-UI markdown guidance");
        assertFalse(prompt.toLowerCase().contains("lewis"), "only web chat draws the lewis fence");
        assertFalse(prompt.contains("language hint structure"), "only web chat draws the structure fence");
        assertFalse(prompt.contains("language hint visual"), "only web chat draws the visual fence");
    }

    @Test
    void slackChannelSkipsGuidanceSection() {
        var agent = newAgent("spa-channel-slack");
        var prompt = SystemPromptAssembler.assemble(agent, null, null, "slack").systemPrompt();
        assertFalse(prompt.contains("Channel Guidance"),
                "slack has no registered guidance — section must be omitted");
        assertFalse(prompt.toLowerCase().contains("lewis"), "only web chat draws the lewis fence");
        assertFalse(prompt.contains("language hint structure"), "only web chat draws the structure fence");
        assertFalse(prompt.contains("language hint visual"), "only web chat draws the visual fence");
    }

    @Test
    void whatsappChannelSkipsGuidanceSection() {
        var agent = newAgent("spa-channel-wa");
        var prompt = SystemPromptAssembler.assemble(agent, null, null, "whatsapp").systemPrompt();
        assertFalse(prompt.contains("Channel Guidance"));
        assertFalse(prompt.toLowerCase().contains("lewis"), "only web chat draws the lewis fence");
        assertFalse(prompt.contains("language hint structure"), "only web chat draws the structure fence");
        assertFalse(prompt.contains("language hint visual"), "only web chat draws the visual fence");
    }

    @Test
    void unknownChannelSkipsGuidanceSection() {
        var agent = newAgent("spa-channel-unknown");
        var prompt = SystemPromptAssembler.assemble(agent, null, null, "rocketchat").systemPrompt();
        assertFalse(prompt.contains("Channel Guidance"),
                "unrecognized channels must not trigger guidance");
    }

    @Test
    void chatAudienceReadsPrivateOrGroupOffTheConversationsPeerKey() {
        var agent = newAgent("spa-chat-audience");
        assertAudience(agent, "whatsapp", "447911111111", "This WhatsApp chat is private and one-to-one");
        assertAudience(agent, "whatsapp", "120363012345678901@g.us", "This WhatsApp chat is a group");
        assertAudience(agent, "telegram", AgentRunner.telegramConversationPeerId("42", "private", "42", null),
                "This Telegram chat is private and one-to-one");
        assertAudience(agent, "telegram",
                AgentRunner.telegramConversationPeerId("42", "supergroup", "-1001234567890", null),
                "This Telegram chat is a group");
        assertAudience(agent, "telegram",
                AgentRunner.telegramConversationPeerId("42", "supergroup", "-1001234567890", 7),
                "This Telegram chat is a group");
        assertAudience(agent, "slack", "D0123ABCD", "This Slack chat is private and one-to-one");
        assertAudience(agent, "slack", "C0123ABCD", "This Slack chat is a group");
        assertAudience(agent, "slack", "G0123ABCD", "This Slack chat is a group");
    }

    @Test
    void chatAudienceIsLeftOutWhenThePeerKeyDoesNotDescribeTheChat() {
        var agent = newAgent("spa-chat-audience-none");
        // A subagent's conversation copies its parent's peer key, but its transcript goes only to the parent agent.
        var subagentChild = conversation("telegram", "-1001234567890");
        subagentChild.parentConversation = conversation("telegram", "-1001234567890");
        for (var conv : List.of(conversation("web", "admin"), conversation("telegram", null), subagentChild)) {
            var prompt = SystemPromptAssembler.assemble(agent, null, null, conv.channelType, null, conv).systemPrompt();
            assertFalse(prompt.contains("## Chat Audience"), conv.channelType + " " + conv.peerId);
        }
        assertFalse(SystemPromptAssembler.assemble(agent, null, null, "whatsapp").systemPrompt()
                .contains("## Chat Audience"), "with no conversation there is no peer key to read");
    }

    private static void assertAudience(Agent agent, String channel, String peerId, String expected) {
        var prompt = SystemPromptAssembler.assemble(agent, null, null, channel, null, conversation(channel, peerId))
                .systemPrompt();
        assertTrue(prompt.contains("## Chat Audience\n" + expected), channel + " " + peerId);
        assertTrue(prompt.indexOf("## Chat Audience") < prompt.indexOf(SystemPromptAssembler.CACHE_BOUNDARY_MARKER),
                "the audience is fixed for the conversation, so it belongs in the cacheable prefix");
    }

    private static Conversation conversation(String channel, String peerId) {
        var conv = new Conversation();
        conv.channelType = channel;
        conv.peerId = peerId;
        return conv;
    }

    @Test
    void nullChannelSkipsGuidanceSection() {
        var agent = newAgent("spa-channel-null");
        var prompt = SystemPromptAssembler.assemble(agent, null, null, null).systemPrompt();
        assertFalse(prompt.contains("Channel Guidance"));
    }

    @Test
    void channelTypeIsCaseInsensitive() {
        var agent = newAgent("spa-channel-case");
        var prompt = SystemPromptAssembler.assemble(agent, null, null, "TELEGRAM").systemPrompt();
        assertTrue(prompt.contains("Channel Guidance (telegram)"),
                "uppercase channelType must still resolve to the telegram body");
    }

    // =====================
    // Execution Bias memory bullet tracks MemoryAutoCapture.captureEligible
    // =====================

    @Test
    void autocaptureOnAgentIsToldItRemembersAutomatically() {
        var agent = newAgent("spa-mem-on");

        var prompt = SystemPromptAssembler.assemble(agent, "test").systemPrompt();

        assertTrue(prompt.contains("You remember durable facts automatically"),
                "an autocapture-enabled agent keeps the automatic-capture guidance");
        assertFalse(prompt.contains("Automatic memory capture is not running for this conversation"),
                "the off-variant must not appear for an autocapture-enabled agent");
    }

    @Test
    void autocaptureOffAgentIsToldToStoreOnlyWhenDirected() {
        var agent = newAgent("spa-mem-off");
        agent.memoryAutocaptureEnabled = false;
        agent.save();

        var prompt = SystemPromptAssembler.assemble(agent, "test").systemPrompt();

        assertTrue(prompt.contains("Automatic memory capture is not running for this conversation"),
                "an autocapture-disabled agent must be told capture is off");
        assertTrue(prompt.contains("only when the operator explicitly directs you to remember"),
                "storing must be scoped to an explicit operator instruction");
        assertFalse(prompt.contains("You remember durable facts automatically"),
                "the automatic-capture claim must not survive the toggle being off");
        assertFalse(prompt.contains("that is what the automatic capture is for"),
                "the off-variant must not defer proactive saves to a capture that is not running");
    }

    /** Subagents are excluded from capture (JCLAW-539), so they get the same off-variant. */
    @Test
    void subagentIsNotToldItRemembersAutomatically() {
        var parent = newAgent("spa-mem-parent");
        var child = newAgent("spa-mem-child");
        child.parentAgent = parent;
        child.save();

        var prompt = SystemPromptAssembler.assemble(child, "test").systemPrompt();

        assertFalse(prompt.contains("You remember durable facts automatically"),
                "a subagent never gets autocapture, so it must not be told otherwise");
        assertTrue(prompt.contains("Automatic memory capture is not running for this conversation"),
                "a subagent gets the manual-storage guidance");
    }

    /** Voice turns are excluded from capture (JCLAW-866) even with the agent toggle on. */
    @Test
    void voiceConversationDropsTheAutomaticCaptureClaim() {
        var agent = newAgent("spa-mem-voice");

        var prompt = SystemPromptAssembler.assemble(agent, null, null, "voice").systemPrompt();

        assertFalse(prompt.contains("You remember durable facts automatically"),
                "a voice turn is never auto-captured, so the claim must not be made there");
        assertTrue(prompt.contains("Automatic memory capture is not running for this conversation"),
                "a voice turn gets the manual-storage guidance");
    }

    @Test
    void nonVoiceChannelKeepsTheAutomaticCaptureGuidance() {
        var agent = newAgent("spa-mem-web");

        var prompt = SystemPromptAssembler.assemble(agent, null, null, "web").systemPrompt();

        assertTrue(prompt.contains("You remember durable facts automatically"),
                "the voice exclusion must not leak into other channels");
    }

    // =====================
    // Cleanup so workspace dirs don't accumulate across runs
    // =====================

    @AfterAll
    static void cleanupWorkspaceDirs() {
        var root = AgentService.workspaceRoot();
        if (!Files.exists(root)) return;
        try (var stream = Files.list(root)) {
            stream.filter(p -> p.getFileName().toString().startsWith("spa-"))
                    .forEach(SystemPromptAssemblerTest::deleteRecursively);
        } catch (Exception _) {
            // best-effort
        }
    }

    private static void deleteRecursively(Path p) {
        if (!Files.exists(p)) return;
        try (var walk = Files.walk(p)) {
            walk.sorted(Comparator.reverseOrder()).forEach(child -> {
                try { Files.delete(child); } catch (Exception _) { /* best-effort */ }
            });
        } catch (Exception _) {
            // best-effort
        }
    }

    // =====================
    // Loadtest agent: minimal prompt for fair cross-provider benchmarks
    // =====================

    @Test
    void loadtestAgentEmitsOnlySafetyExecutionBiasAndChannelGuidance() throws Exception {
        var agent = newAgent(LoadTestRunner.LOADTEST_AGENT_NAME);
        // Add a workspace file the loadtest path should IGNORE — proves the
        // slim path is genuinely skipping content rather than the test
        // happening to land on an empty workspace.
        writeWorkspaceFile(agent.name, "AGENT.md", "MARKER_AGENT_LOADTEST_SHOULD_NOT_APPEAR");

        var assembled = SystemPromptAssembler.assemble(agent, "anything", null, "web");
        var prompt = assembled.systemPrompt();

        // Dump to /tmp for empirical inspection — operators can cat the file
        // after a test run to see exactly what bytes ship for the
        // loadtest agent. Best-effort; failures here don't break the test.
        try {
            Files.writeString(Path.of("/tmp/jclaw-loadtest-prompt.txt"), prompt);
        } catch (Exception _) { /* ok */ }

        assertTrue(prompt.contains("## Safety"),
                "Safety section must appear in the loadtest prompt");
        assertTrue(prompt.contains("Execution Bias") || prompt.contains("Execution") || prompt.contains("execution"),
                "Execution Bias section must appear in the loadtest prompt");
        assertTrue(prompt.toLowerCase().contains("channel guidance"),
                "Channel Guidance section must appear when channelType is 'web'");

        // Negative assertions — every other section must be absent.
        assertFalse(prompt.contains("MARKER_AGENT_LOADTEST_SHOULD_NOT_APPEAR"),
                "Loadtest path must NOT include workspace file content");
        assertFalse(prompt.contains("Workspace File Delivery"),
                "Loadtest path must NOT include the workspace-file-delivery convention section");
        assertFalse(prompt.contains("Environment"),
                "Loadtest path must NOT include the environment-info section");
        // JCLAW-281: the Execution Bias section now references "Tool Catalog"
        // by name in a behavioral rule about MCP/tools categorization. Assert
        // on the literal section header so this stays a check that the
        // section itself isn't rendered, not that the phrase never appears.
        assertFalse(prompt.contains("## Tool Catalog"),
                "Loadtest path must NOT include the tool-catalog section");
        // Same reasoning as the Tool Catalog assertion above: match the section header,
        // not the word. A bare "memories" also matches the Execution Bias bullet, whose
        // capture-off variant reads "memories already stored are still loaded back for
        // you" — prose about the section, not the section (JCLAW-942).
        assertFalse(prompt.contains(SystemPromptAssembler.RECALL_HEADING),
                "Loadtest path must NOT include the recalled-memories section");
        assertEquals("", assembled.recalledMemories(), "nor recall any for the trailing message");

        assertTrue(assembled.skills().isEmpty(),
                "Loadtest path must return zero skills (regardless of whether disk has any)");
    }

    @Test
    void loadtestAgentSkipsChannelGuidanceWhenChannelHasNone() {
        var agent = newAgent(LoadTestRunner.LOADTEST_AGENT_NAME);
        // Slack has no registered channel guidance → section silently absent.
        var assembled = SystemPromptAssembler.assemble(agent, "x", null, "slack");
        assertFalse(assembled.systemPrompt().toLowerCase().contains("channel guidance"),
                "Channel Guidance section must be absent for channels without registered guidance");
        assertTrue(assembled.systemPrompt().contains("## Safety"),
                "Safety still appears regardless of channel");
    }
}
