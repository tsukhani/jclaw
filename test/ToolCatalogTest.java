import agents.ToolCatalog;
import agents.ToolRegistry;
import jobs.ToolRegistrationJob;
import models.Agent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Verifies JCLAW-71 behavior: the system-prompt Tool Catalog groups tools by
 * category in canonical order (System → Files → Web → Utilities), excludes
 * system tools, and respects the per-agent disabled set.
 */
class ToolCatalogTest extends UnitTest {


    @BeforeEach
    void saveRegistry() {
        // JCLAW-894: install the canonical native set, so this class starts from a known
        // baseline rather than whatever an earlier class in this JVM last published.
        ToolRegistryFixture.canonicalForTest();
    }

    @AfterEach
    void restoreRegistry() {
        ToolRegistryFixture.release();
    }

    @Test
    void catalogGroupsToolsByCanonicalCategoryOrder() {
        ToolRegistry.publish(List.of(
                stubTool("notes",   "Utilities", "Keep notes"),
                stubTool("grep",    "Files",     "Search files"),
                stubTool("curl",    "Web",       "Fetch a URL"),
                stubTool("sudo",    "System",    "Elevated shell commands")
        ));

        var catalog = ToolCatalog.formatCatalogForPrompt(Set.of());

        assertTrue(catalog.contains("### System"), "System heading present");
        assertTrue(catalog.contains("### Files"), "Files heading present");
        assertTrue(catalog.contains("### Web"), "Web heading present");
        assertTrue(catalog.contains("### Utilities"), "Utilities heading present");

        // Canonical ordering: System before Files before Web before Utilities.
        var systemIdx = catalog.indexOf("### System");
        var filesIdx = catalog.indexOf("### Files");
        var webIdx = catalog.indexOf("### Web");
        var utilsIdx = catalog.indexOf("### Utilities");
        assertTrue(systemIdx < filesIdx, "System precedes Files");
        assertTrue(filesIdx < webIdx, "Files precedes Web");
        assertTrue(webIdx < utilsIdx, "Web precedes Utilities");

        // Each tool lands under its own category with a purpose column.
        assertTrue(catalog.contains("| `sudo` | Elevated shell commands |"), "sudo listed in its row");
        assertTrue(catalog.contains("| `grep` | Search files |"), "grep listed in its row");
    }

    @Test
    void categoriesOutsideTheCanonicalSetFollowItInFirstSeenOrder() {
        ToolRegistry.publish(List.of(
                stubTool("zeta",  "Zebra",  "Z one"),
                stubTool("notes", "Files",  "Keep notes"),
                stubTool("alpha", "Apple",  "A one"),
                stubTool("zulu",  "Zebra",  "Z two"),
                stubTool("sudo",  "System", "Elevated shell commands")));

        var lines = ToolCatalog.formatCatalogForPrompt(Set.of()).lines()
                .filter(line -> line.startsWith("### ") || line.startsWith("| `")).toList();

        assertEquals(List.of("### System", "| `sudo` | Elevated shell commands |",
                "### Files", "| `notes` | Keep notes |",
                "### Zebra", "| `zeta` | Z one |", "| `zulu` | Z two |",
                "### Apple", "| `alpha` | A one |"), lines);
    }

    @Test
    void catalogExcludesGroupedToolsBecauseTheyOwnTheirOwnSection() {
        // JCLAW-281: MCP servers (and any other grouped tool source) render
        // in their own ## MCP Servers section via McpServerCatalog, so the
        // ## Tool Catalog is native-only.
        ToolRegistry.publish(List.of(
                stubTool("notes",   "Utilities", "Keep notes"),
                stubMcpTool("mcp_jira_get_issue", "jira", "Look up an issue")
        ));

        var catalog = ToolCatalog.formatCatalogForPrompt(Set.of());

        assertTrue(catalog.contains("notes"), "native tool appears");
        assertFalse(catalog.contains("mcp_jira_get_issue"), "grouped tool excluded from Tool Catalog");
    }

    @Test
    void catalogSkipsDisabledTools() {
        ToolRegistry.publish(List.of(
                stubTool("allowed",  "Utilities", "Allowed tool"),
                stubTool("disabled", "Utilities", "Disabled tool")
        ));

        var catalog = ToolCatalog.formatCatalogForPrompt(Set.of("disabled"));

        assertTrue(catalog.contains("allowed"));
        assertFalse(catalog.contains("disabled"));
    }

    @Test
    void catalogIsEmptyStringWhenOnlyGroupedToolsAreRegistered() {
        ToolRegistry.publish(List.of(
                stubMcpTool("mcp_jira_get_issue", "jira", "Look up an issue")
        ));
        assertEquals("", ToolCatalog.formatCatalogForPrompt(Set.of()));
    }

    @Test
    @SuppressWarnings("java:S3415") // false positive: List.of(...) IS the expected literal; the constant is the value under test.
    void canonicalCategoryOrderMatchesFrontendTaxonomy() {
        // Keep this list in sync with frontend/composables/useToolMeta.ts:TOOL_CATEGORIES.
        // JCLAW-72 collapses the dual source of truth; until then this guards drift.
        // "MCP" added by JCLAW-33 — every McpToolAdapter reports that category.
        assertEquals(List.of("System", "Files", "Web", "Utilities", "MCP"),
                ToolCatalog.CANONICAL_CATEGORY_ORDER);
    }

    @Test
    void defaultCategoryOnToolInterfaceIsUtilities() {
        var anonymous = new ToolRegistry.Tool() {
            @Override public String name() { return "anon"; }
            @Override public String description() { return "no override"; }
            @Override public Map<String, Object> parameters() { return Map.of(); }
            @Override public String execute(String argsJson, Agent agent) { return ""; }
        };
        assertEquals("Utilities", anonymous.category());
    }

    @Test
    void groupedToolsAreFullyExcludedFromNativeCatalog() {
        // JCLAW-281: MCP-style grouped tools no longer collapse into a
        // wildcard row in this catalog — they render in their own ## MCP
        // Servers section via McpServerCatalog. Native tools render here
        // unchanged.
        ToolRegistry.publish(List.of(
                stubTool("filesystem", "Files", "Read and write files"),
                stubMcpTool("mcp_jira_get_issue",    "jira", "Look up an issue"),
                stubMcpTool("mcp_jira_create_issue", "jira", "Create an issue")
        ));

        var catalog = ToolCatalog.formatCatalogForPrompt(Set.of());

        assertTrue(catalog.contains("`filesystem`"), "native tool row preserved");
        assertFalse(catalog.contains("mcp_jira"),
                "grouped tools completely absent (their section is built by McpServerCatalog)");
    }

    private static ToolRegistry.Tool stubTool(String name, String category, String summary) {
        return new ToolRegistry.Tool() {
            @Override public String name() { return name; }
            @Override public String description() { return summary; }
            @Override public String summary() { return summary; }
            @Override public String category() { return category; }
            @Override public Map<String, Object> parameters() { return Map.of(); }
            @Override public String execute(String argsJson, Agent agent) { return ""; }
        };
    }

    private static ToolRegistry.Tool stubMcpTool(String name, String server, String summary) {
        return new ToolRegistry.Tool() {
            @Override public String name() { return name; }
            @Override public String description() { return summary; }
            @Override public String summary() { return summary; }
            @Override public String category() { return "MCP"; }
            @Override public String group() { return server; }
            @Override public Map<String, Object> parameters() { return Map.of(); }
            @Override public String execute(String argsJson, Agent agent) { return ""; }
        };
    }

    @Test
    void validateSkillToolsEmptyRequiredListYieldsEmptyResult() {
        var result = ToolCatalog.validateSkillTools(Set.of(), List.of());
        assertTrue(result.unknown().isEmpty());
        assertTrue(result.disabled().isEmpty());
        assertTrue(result.isOk());
    }

    @Test
    void validateSkillToolsNullRequiredListYieldsEmptyResult() {
        var result = ToolCatalog.validateSkillTools(Set.of(), null);
        assertTrue(result.unknown().isEmpty());
        assertTrue(result.disabled().isEmpty());
    }

    @Test
    void validateSkillToolsSkipsBlankAndNullEntries() {
        var result = ToolCatalog.validateSkillTools(Set.of(),
                Arrays.asList(null, "", "   ", "filesystem"));
        // Blank/null entries are silently dropped; only filesystem (known) is processed.
        assertTrue(result.unknown().isEmpty());
        assertTrue(result.disabled().isEmpty(),
                "filesystem isn't in the disabled set");
    }

    @Test
    void validateSkillToolsReportsUnknownToolsExplicitly() {
        var result = ToolCatalog.validateSkillTools(Set.of(),
                List.of("definitely-not-a-real-tool"));
        assertEquals(List.of("definitely-not-a-real-tool"), result.unknown());
        assertTrue(result.disabled().isEmpty());
    }

    @Test
    void registerAllMakesSkillRequiredBuiltinsKnown() {
        // JCLAW-411 regression for the boot-ordering race: when an overdue task
        // fires before ToolRegistrationJob publishes, the ToolRegistry is empty,
        // so a skill's required built-ins all read as "unknown" and the skill is
        // excluded (and the firing task runs tool-less). The bootstrap fix calls
        // ToolRegistrationJob.registerAll() before starting the scheduler.
        var required = List.of("datetime", "web_search", "web_fetch");

        // Simulate the not-yet-registered boot window.
        ToolRegistry.publish(List.of());
        var beforeReg = ToolCatalog.validateSkillTools(Set.of(), required);
        assertFalse(beforeReg.isOk(), "empty registry must report the skill's tools as missing");
        assertEquals(3, beforeReg.unknown().size(),
                "all three required built-ins are unknown when the registry is empty");

        // What the bootstrap now does before built.start().
        ToolRegistrationJob.registerAll();
        var afterReg = ToolCatalog.validateSkillTools(Set.of(), required);
        assertTrue(afterReg.isOk(),
                "after registerAll the daily-briefing skill's required tools are all known");
        assertTrue(afterReg.unknown().isEmpty(), "no required tool should be unknown after registerAll");
    }

    @Test
    void validateSkillToolsReportsDisabledKnownTools() {
        // filesystem is registered; pretending the agent has it disabled.
        var result = ToolCatalog.validateSkillTools(
                Set.of("filesystem"),
                List.of("filesystem"));
        assertTrue(result.unknown().isEmpty());
        assertEquals(List.of("filesystem"), result.disabled());
        assertFalse(result.isOk());
    }

    @Test
    void validateSkillToolsAllKnownRequiredDisabledStillReportsThem() {
        var result = ToolCatalog.validateSkillTools(
                Set.of("filesystem"),
                List.of("filesystem", "exec"));
        assertEquals(List.of("filesystem"), result.disabled());
    }
}
