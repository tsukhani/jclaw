import agents.SkillLoader;
import agents.SystemPromptAssembler;
import agents.ToolRegistry;
import mcp.McpGrants;
import models.Agent;
import models.ScrapeJob;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import services.AgentService;
import services.Tx;
import services.scrape.ScrapeIndex;
import tools.ScrapeSearchTool;
import tools.scrape.CrawlListener;

import java.util.List;
import java.util.Set;
import java.util.stream.IntStream;

/**
 * {@code scrape_search} (JF-1830): what it gives the agent that owns a scrape and keeps from every other, and that an
 * agent's prompt and tool list hold it only while one of its scrapes is indexed.
 */
class ScrapeSearchToolTest extends ScrapeIndexUnitTest {

    private static final String SEARCH_OFF = "Error: none of your scrapes can be searched now: their search was switched off, "
            + "or they were deleted. The pages of a scrape that is still there are in its workspace folder.";

    @BeforeEach
    void registerTheTools() {
        ToolRegistryFixture.canonicalForTest();
        ToolRegistry.clearDisabledToolsCache();
    }

    @AfterEach
    void restoreTheTools() {
        ToolRegistry.clearDisabledToolsCache();
        ToolRegistryFixture.release();
    }

    // ==================== what it finds ====================

    @Test
    void theAgentThatOwnsTheScrapeGetsThePagesAddressTextAndFile() {
        var agent = agent("ss-own");
        var scrape = searchable(scraped(agent, fetched(SITE + "a", "# Alpha\n\nThe walrus eats clams."), fetched(SITE + "b", "Nothing.")));

        assertEquals("""
                1 page(s) hold "walrus":
                - https://jobs.test/a
                  scrape %1$d, version 1, file scrapes/%1$d/v1/0001.md
                  # Alpha The walrus eats clams.""".formatted(scrape), ask(agent, "{\"query\": \"walrus\"}"));
        assertEquals("No page of scrape %d (%s) holds \"seal\".".formatted(scrape, urlOf(scrape)), ask(agent, "{\"query\": \"seal\"}"));
    }

    @Test
    void itSearchesEveryIndexedScrapeOfTheAgentOrTheOneNamed() {
        var agent = agent("ss-several");
        var first = searchable(scraped(agent, fetched(SITE + "a", "walrus one")));
        var second = searchable(scraped(agent, fetched(SITE + "b", "walrus two")));
        var off = scraped(agent, fetched(SITE + "c", "walrus three"));

        assertEquals(List.of(SITE + "a", SITE + "b"), addresses(ask(agent, "{\"query\": \"walrus\"}")));
        assertEquals(List.of(SITE + "b"), addresses(ask(agent, "{\"query\": \"walrus\", \"scrape\": %d}".formatted(second))));
        assertEquals("Error: you have no indexed scrape %d. You can search scrape %d (%s), scrape %d (%s)."
                .formatted(off, first, urlOf(first), second, urlOf(second)),
                ask(agent, "{\"query\": \"walrus\", \"scrape\": %d}".formatted(off)));
    }

    @Test
    void noOtherAgentGetsAnythingOfTheScrapeMainAndItsOwnSubagentIncluded() {
        var owner = agent("ss-owner");
        var scrape = searchable(scraped(owner, fetched(SITE + "a", "walrus")));
        var helper = agent("ss-helper");
        Tx.run(() -> {
            Agent row = Agent.findById(helper.id);
            row.parentAgent = Agent.findById(owner.id);
            row.save();
        });
        var helpers = searchable(scraped(helper, fetched(SITE + "h", "clam")));
        var stranger = agent("ss-stranger");
        var strangers = searchable(scraped(stranger, fetched(SITE + "s", "clam")));
        var main = Tx.run(ConversationTagToolTest::mainAgent);

        for (var other : List.of(main, agent("ss-none"))) {
            assertEquals(SEARCH_OFF, ask(other, "{\"query\": \"walrus\"}"), other.name);
            assertEquals(SEARCH_OFF, ask(other, "{\"query\": \"walrus\", \"scrape\": %d}".formatted(scrape)), other.name);
            assertFalse(offered(other), other.name);
        }
        assertOwnOnly(helper, helpers, scrape);
        assertOwnOnly(stranger, strangers, scrape);
        assertEquals(List.of(), addresses(ask(owner, "{\"query\": \"clam\"}")), "nor a parent its subagent's");
    }

    private static void assertOwnOnly(Agent other, Long own, Long scrape) {
        assertEquals("No page of scrape %d (%s) holds \"walrus\".".formatted(own, urlOf(own)), ask(other, "{\"query\": \"walrus\"}"));
        assertEquals("Error: you have no indexed scrape %d. You can search scrape %d (%s).".formatted(scrape, own, urlOf(own)),
                ask(other, "{\"query\": \"walrus\", \"scrape\": %d}".formatted(scrape)),
                "answered as a scrape that does not exist is");
        assertEquals("Error: you have no indexed scrape -1. You can search scrape %d (%s).".formatted(own, urlOf(own)),
                ask(other, "{\"query\": \"walrus\", \"scrape\": -1}"));
    }

    @Test
    void itReturnsTenPagesUnlessAskedForAnotherNumberAndNeverMoreThanThirty() {
        var agent = agent("ss-limit");
        searchable(scraped(agent, IntStream.rangeClosed(1, 31).mapToObj(i -> fetched(SITE + i, "walrus " + i)).toArray(CrawlListener.Page[]::new)));

        var ten = ask(agent, "{\"query\": \"walrus\"}");
        assertEquals(10, addresses(ten).size());
        assertEquals("10 page(s) hold \"walrus\", and more do; these match best:", ten.lines().findFirst().orElseThrow());
        assertEquals(1, addresses(ask(agent, "{\"query\": \"walrus\", \"limit\": 0}")).size());
        assertEquals(30, addresses(ask(agent, "{\"query\": \"walrus\", \"limit\": 31}")).size());
    }

    @Test
    void aCallItCannotReadIsAnsweredWithWhatIsWrong() {
        var agent = agent("ss-arguments");
        searchable(scraped(agent, fetched(SITE + "a", "walrus")));

        for (var args : List.of("{}", "{\"query\": null}", "{\"query\": \"  \"}")) {
            assertEquals("Error: 'query' is required.", ask(agent, args), args);
        }
        for (var args : List.of("{\"query\": \"walrus\", \"scrape\": \"first\"}", "{\"query\": \"walrus\", \"limit\": \"all\"}")) {
            assertEquals("Error: 'scrape' and 'limit' must be whole numbers.", ask(agent, args), args);
        }
    }

    @Test
    void whatItReturnsCountsAsOutsideContentAsAFetchedPageDoes() {
        var agent = agent("ss-outside");
        for (var tool : List.of("web_fetch", ScrapeSearchTool.TOOL_NAME)) {
            assertTrue(ToolRegistry.readsOutsideContent(tool, "{\"query\": \"walrus\"}", agent), tool);
        }
    }

    // ==================== what it says while a search is short ====================

    @Test
    void itSaysWhichScrapesAreNotSearchedYetAndWhichCannotBe() {
        var agent = agent("ss-waiting");
        var ready = searchable(scraped(agent, fetched(SITE + "a", "walrus")));
        var waiting = searchable(scraped(agent, fetched(SITE + "b", "walrus")));
        waiting(waiting, null);

        var indexing = "Scrape %d (%s) is being indexed now, so its pages are not searched yet.".formatted(waiting, urlOf(waiting));
        var answer = ask(agent, "{\"query\": \"walrus\"}");
        assertEquals(List.of(SITE + "a"), addresses(answer));
        assertTrue(answer.endsWith("\n\n" + indexing), answer);
        assertEquals("Error: nothing was searched. " + indexing, ask(agent, "{\"query\": \"walrus\", \"scrape\": %d}".formatted(waiting)));

        waiting(waiting, "No space left on device");
        assertEquals("Error: nothing was searched. Scrape %d (%s) could not be indexed, so its pages are not searched."
                .formatted(waiting, urlOf(waiting)), ask(agent, "{\"query\": \"walrus\", \"scrape\": %d}".formatted(waiting)));
        assertEquals(List.of(SITE + "a"), addresses(ask(agent, "{\"query\": \"walrus\", \"scrape\": %d}".formatted(ready))));
    }

    /** Puts a scrape's row back to one whose latest version is still to be indexed, or could not be. */
    private static void waiting(Long scrape, String error) {
        Tx.run(() -> {
            var row = ScrapeIndex.of(scrape);
            row.version = null;
            row.error = error;
            row.save();
        });
    }

    // ==================== when it is offered ====================

    @Test
    void anAgentHasTheToolFromTheTurnAfterItsFirstScrapeIsIndexedUntilItsLastIsSwitchedOff() {
        var agent = withASkill(agent("ss-offered"));
        var scrape = scraped(agent, fetched(SITE + "a", "walrus"));
        assertFalse(offered(agent));

        searchable(scrape);
        // The worker forgets the agent's tools just after it commits that the scrape is indexed.
        AwaitFixture.await().atMost(WAIT).untilAsserted(() -> assertTrue(offered(agent)));
        assertTrue(prompt(agent).contains("| `scrape_search` |"));

        waiting(scrape, null);
        ToolRegistry.clearDisabledToolsCache();
        assertTrue(offered(agent), "a turn while a newer version is indexed keeps it");

        assertTrue(ScrapeIndex.turnOff(scrape));
        assertFalse(offered(agent));
        assertEquals(SEARCH_OFF, ask(agent, "{\"query\": \"walrus\"}"), "a turn that was offered it before the switch");
    }

    @Test
    void thePromptAndToolsOfAnAgentWithNoIndexedScrapeAreAsTheyWereWithoutTheTool() throws Exception {
        var agent = withASkill(agent("ss-same"));
        scraped(agent, fetched(SITE + "a", "walrus"));
        var prompt = prompt(agent);
        assertTrue(prompt.contains("| `web_scrape` |"), "the prompt lists the agent's tools");
        var tools = Tx.run(() -> ToolRegistry.getToolDefsForAgent(agent));

        ToolRegistryFixture.withTools(ToolRegistry.listTools().stream()
                .filter(tool -> !tool.name().equals(ScrapeSearchTool.TOOL_NAME)).toList(), () -> {
                    ToolRegistry.clearDisabledToolsCache();
                    assertEquals(prompt(agent), prompt);
                    assertEquals(Tx.run(() -> ToolRegistry.getToolDefsForAgent(agent)), tools);
                });
    }

    @Test
    void theToolSwitchStillKeepsItFromAnAgentWithAnIndexedScrape() {
        var agent = agent("ss-switch");
        searchable(scraped(agent, fetched(SITE + "a", "walrus")));
        Tx.run(() -> {
            var row = McpGrants.newRow(Agent.findById(agent.id), ScrapeSearchTool.TOOL_NAME);
            row.enabled = false;
            row.save();
        });
        ToolRegistry.clearDisabledToolsCache();

        assertFalse(offered(agent));
    }

    @Test
    void aGuestsTurnOfMainIsNotOfferedItAndAGuestsTurnOfAnotherAgentIs() {
        var agent = agent("ss-guest");
        searchable(scraped(agent, fetched(SITE + "a", "walrus")));

        assertTrue(Tx.run(() -> ToolRegistry.turnDisabled(agent, null, false, true)).contains(ScrapeSearchTool.TOOL_NAME));
        assertFalse(Tx.run(() -> ToolRegistry.turnDisabled(agent, null, false, false)).contains(ScrapeSearchTool.TOOL_NAME));
    }

    // ==================== helpers ====================

    private static String ask(Agent agent, String args) {
        return new ScrapeSearchTool().execute(args, agent);
    }

    /** The pages an answer lists, by address, in one order. */
    private static List<String> addresses(String answer) {
        return answer.lines().filter(line -> line.startsWith("- ")).map(line -> line.substring(2)).sorted().toList();
    }

    private static boolean offered(Agent agent) {
        Set<String> disabled = Tx.run(() -> ToolRegistry.loadDisabledTools(agent));
        boolean listed = Tx.run(() -> ToolRegistry.getToolDefsForAgent(agent)).stream()
                .anyMatch(def -> def.function().name().equals(ScrapeSearchTool.TOOL_NAME));
        assertEquals(!disabled.contains(ScrapeSearchTool.TOOL_NAME), listed, "the prompt and the request name the same tools");
        return listed;
    }

    /** A prompt lists the agent's tools only beside its skills. */
    private static Agent withASkill(Agent agent) {
        AgentService.writeWorkspaceFile(agent.name, "skills/tides/SKILL.md", """
                ---
                name: tides
                description: Reads tide tables.
                ---
                # Tides
                """);
        SkillLoader.clearCache();
        return agent;
    }

    private static String prompt(Agent agent) {
        return Tx.run(() -> SystemPromptAssembler.assemble(Agent.findById(agent.id), "walrus")).systemPrompt();
    }

    private static String urlOf(Long scrape) {
        return Tx.run(() -> ScrapeJob.<ScrapeJob>findById(scrape).url);
    }
}
