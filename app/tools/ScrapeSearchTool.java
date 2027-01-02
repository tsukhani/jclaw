package tools;

import agents.ToolAction;
import agents.ToolRegistry;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import models.Agent;
import models.ScrapeJobIndex;
import org.jspecify.annotations.Nullable;
import services.Tx;
import services.scrape.ScrapeIndex;
import services.search.LuceneIndexer;
import services.search.SearchIndexRebuild;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Searches the pages of the scrapes the operator made searchable, for the agent that owns them (JF-1830).
 *
 * <p>An agent searches the scrapes its own {@code web_scrape} or the operator's form filed under it, and no other's: not
 * those of a subagent or of its parent, and main gets nothing more than any other agent. A scrape that is not the caller's
 * is answered as one that does not exist.
 */
public class ScrapeSearchTool implements ToolRegistry.Tool {

    public static final String TOOL_NAME = "scrape_search";
    private static final String PARAM_QUERY = "query";
    private static final String PARAM_SCRAPE = "scrape";
    private static final String PARAM_LIMIT = "limit";
    private static final int DEFAULT_LIMIT = 10;
    static final int MAX_LIMIT = 30;

    @Override
    public String name() { return TOOL_NAME; }

    @Override
    public String category() { return "Web"; }

    @Override
    public String icon() { return "search"; }

    @Override
    public String shortDescription() {
        return "Search the pages of this agent's background scrapes. An agent has it only while one of its scrapes is "
                + "indexed, which the scrape's page switches on.";
    }

    @Override
    public List<ToolAction> actions() {
        return List.of(new ToolAction("search", "Find the pages of this agent's indexed scrapes that hold the given words."));
    }

    @Override
    public String description() {
        return """
                Search the pages your background scrapes have read, by word. Returns the pages that hold every word \
                given, best match first, each with its address, the text around the match and its file in your \
                workspace, which holds the whole page. It is quicker than reading a scrape's files one by one. \
                Required: `query` (words; a word also matches longer words that begin with it, and it matches words, \
                not meaning, so try other words for the same thing before you say a page does not exist). \
                Optional: `scrape` (the number of one scrape; all your indexed scrapes otherwise); `limit` (1-%d, \
                default %d). It searches the latest version of each scrape.""".formatted(MAX_LIMIT, DEFAULT_LIMIT);
    }

    @Override
    public String summary() {
        return "Search the pages of your background scrapes by word.";
    }

    @Override
    public Map<String, Object> parameters() {
        var props = new LinkedHashMap<String, Object>();
        props.put(PARAM_QUERY, Map.of(SchemaKeys.TYPE, SchemaKeys.STRING,
                SchemaKeys.DESCRIPTION, "Words every page returned must hold (required)."));
        props.put(PARAM_SCRAPE, Map.of(SchemaKeys.TYPE, SchemaKeys.INTEGER,
                SchemaKeys.DESCRIPTION, "The number of the one scrape to search (default: all your indexed scrapes)."));
        props.put(PARAM_LIMIT, Map.of(SchemaKeys.TYPE, SchemaKeys.INTEGER,
                SchemaKeys.DESCRIPTION, "Maximum pages to return (1-" + MAX_LIMIT + ", default " + DEFAULT_LIMIT + ")."));
        return Map.of(
                SchemaKeys.TYPE, SchemaKeys.OBJECT,
                SchemaKeys.PROPERTIES, props,
                SchemaKeys.REQUIRED, List.of(PARAM_QUERY));
    }

    /** Read-only. */
    @Override
    public boolean parallelSafe() { return true; }

    @Override
    public boolean offeredTo(Agent agent) {
        return agent.id != null && ScrapeIndex.searchableBy(agent.id);
    }

    @Override
    public String execute(String argsJson, Agent agent) {
        var args = JsonParser.parseString(argsJson).getAsJsonObject();
        if (!given(args, PARAM_QUERY) || args.get(PARAM_QUERY).getAsString().isBlank()) {
            return "Error: 'query' is required.";
        }
        var query = args.get(PARAM_QUERY).getAsString().strip();
        Long scrape;
        int limit;
        try {
            scrape = given(args, PARAM_SCRAPE) ? args.get(PARAM_SCRAPE).getAsLong() : null;
            limit = given(args, PARAM_LIMIT) ? Math.clamp(args.get(PARAM_LIMIT).getAsInt(), 1, MAX_LIMIT) : DEFAULT_LIMIT;
        } catch (NumberFormatException _) {
            return "Error: 'scrape' and 'limit' must be whole numbers.";
        }
        var own = Tx.run(() -> ScrapeIndex.ofAgent(agent.id));
        if (own.isEmpty()) {
            return "Error: none of your scrapes can be searched now: their search was switched off, or they were deleted. "
                    + "The pages of a scrape that is still there are in its workspace folder.";
        }
        var asked = scrape == null ? own : own.stream().filter(index -> index.job.id.equals(scrape)).toList();
        if (asked.isEmpty()) return "Error: you have no indexed scrape %d. You can search %s.".formatted(scrape, named(own));
        return search(asked, query, limit);
    }

    private static boolean given(JsonObject args, String name) {
        return args.has(name) && !args.get(name).isJsonNull();
    }

    private static String search(List<ScrapeJobIndex> asked, String query, int limit) {
        var ready = asked.stream().filter(index -> index.version != null).toList();
        var notReady = notReady(asked);
        if (ready.isEmpty()) return "Error: nothing was searched. " + notReady;
        // Before the search: a rebuild that ends between the two leaves a needless line, not a false "no page".
        var note = SearchIndexRebuild.state().agentNote(LuceneIndexer.Scope.SCRAPE_PAGE);
        ScrapeIndex.Found found;
        try {
            found = ScrapeIndex.search(ready.stream().map(index -> index.job.id).toList(), query, limit);
        } catch (IOException e) {
            return "Error: the search index cannot be read now (%s). The pages are in the workspace folders of your scrapes."
                    .formatted(e.getMessage());
        }
        var answer = new StringBuilder(found.hits().isEmpty()
                ? "No page of %s holds \"%s\".".formatted(named(ready), query)
                : pages(found, query));
        if (found.filesGone() > 0) {
            answer.append("\n\nPages left out because their file is gone from the workspace: ").append(found.filesGone()).append('.');
        }
        if (notReady != null) answer.append("\n\n").append(notReady);
        if (note != null) answer.append("\n\n").append(note);
        return answer.toString();
    }

    private static String pages(ScrapeIndex.Found found, String query) {
        var hits = found.hits().stream()
                .map(hit -> "- %s%n  scrape %d, version %d, file %s%n  %s".formatted(hit.url(), hit.scrapeId(), hit.version(),
                        hit.file(), hit.snippet()))
                .collect(Collectors.joining("\n"));
        return "%d page(s) hold \"%s\"%s:%n%s".formatted(found.hits().size(), query,
                found.more() ? ", and more do; these match best" : "", hits);
    }

    /** What a search leaves out of {@code asked} for now, or null when it leaves out none. */
    private static @Nullable String notReady(List<ScrapeJobIndex> asked) {
        var waiting = asked.stream().filter(index -> index.version == null).toList();
        if (waiting.isEmpty()) return null;
        return waiting.stream()
                .map(index -> index.error == null
                        ? "Scrape %d (%s) is being indexed now, so its pages are not searched yet.".formatted(index.job.id, index.job.url)
                        : "Scrape %d (%s) could not be indexed, so its pages are not searched.".formatted(index.job.id, index.job.url))
                .collect(Collectors.joining("\n"));
    }

    private static String named(List<ScrapeJobIndex> indexed) {
        return indexed.stream().map(index -> "scrape %d (%s)".formatted(index.job.id, index.job.url))
                .collect(Collectors.joining(", "));
    }
}
