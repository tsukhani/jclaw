package tools;

import agents.ToolAction;
import agents.ToolContext;
import agents.ToolRegistry;
import com.google.gson.JsonParser;
import models.Agent;
import models.Message;
import org.jspecify.annotations.Nullable;
import play.db.jpa.JPA;
import services.AgentService;
import services.ConversationService;
import services.TimezoneResolver;
import services.Tx;
import services.search.LuceneIndexer;
import services.search.MessageSearch;
import services.search.SearchIndexRebuild;

import java.io.IOException;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * JCLAW-1065: keyword search over conversation history, on the BM25 index the
 * write path already maintains. Companion to {@link ConversationHistoryTool},
 * which reads a subagent run's transcript by runId; this finds a conversation
 * when the caller does not know which one it is.
 *
 * <p><b>Permission model.</b> A caller reaches its own conversations and those of
 * every agent beneath it in the subagent tree, at any depth — work it delegated is
 * still its own. It reaches no other agent's: a second top-level agent's history is
 * invisible, and so is a sibling's. The boundary is a subtree-ownership predicate
 * applied in SQL against {@code callingAgent}, which the runtime supplies; no tool
 * argument takes part in it. On a turn the owner does not read alone it narrows to
 * the conversation in progress ({@link ConversationToolReach#ownerTurn}).
 */
public class ConversationSearchTool implements ToolRegistry.Tool {

    /** Public so the default-package tests can name it without a literal. */
    public static final String TOOL_NAME = "conversation_search";
    private static final String PARAM_QUERY = "query";
    private static final String PARAM_LIMIT = "limit";
    private static final String PARAM_INCLUDE_CURRENT = "includeCurrent";

    /**
     * Stands in for "no current conversation" — the tool also runs outside a chat turn,
     * from a task fire. No row carries a negative id, so the exclusion matches nothing
     * and the query stays one static string rather than two assembled at runtime.
     */
    private static final long NO_CONVERSATION = -1L;

    /** Stands in for "no row of the current conversation is out of view": no row predates it. */
    private static final Instant NO_HISTORY_START = Instant.EPOCH;

    /**
     * The permission boundary and the self-exclusion, as one query. Every value is bound;
     * nothing is concatenated at runtime, so there is no shape here for a reader — or a
     * scanner — to mistake for an injection site. On a turn others read, the boundary is
     * the conversation in progress alone (JF-1033): the caller's own conversations hold
     * every guest's chat.
     */
    private static final String READABLE_JPQL = """
            SELECT m FROM Message m
             WHERE m.id IN :ids
               AND m.conversation.agent.id IN :agentIds
               AND (:anyConversation = true OR m.conversation.id = :onlyId)
               AND (m.conversation.id <> :excludedId OR m.createdAt < :historyStart)
            """;
    private static final String NO_CONVERSATION_IN_PROGRESS = "Error: others read this task's replies, so "
            + "conversation_search searches only the conversation in progress, and a task runs in none.";
    static final int DEFAULT_LIMIT = 20;
    static final int MAX_LIMIT = 50;

    /**
     * Message ids pulled from Lucene before the permission filter runs. The index
     * carries no owner field, so the boundary can only be applied afterwards in SQL
     * — a window near {@link #MAX_LIMIT} would let another agent's hits consume it
     * and return nothing. Kept far above the ceiling so the filter has slack.
     */
    private static final int LUCENE_WINDOW = 500;

    /**
     * Result timestamps, in the operator's zone, labeled with the zone's NAME rather
     * than its numeric offset. A model reads "11:09 +08:00" as a time it may normalize
     * and hands back 03:09 — the UTC value — still labeled +08. A named zone cannot be
     * applied arithmetically, so the value stays put. Per line, not once in a header,
     * because the compression pipeline can summarize whole lines away.
     */
    private static final DateTimeFormatter STAMP_FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

    /** Characters of message body returned per hit. */
    private static final int SNIPPET_CHARS = 300;

    @Override
    public String name() { return TOOL_NAME; }

    @Override
    public String category() { return "System"; }

    @Override
    public String icon() { return "search"; }

    @Override
    public String shortDescription() {
        return "Search your conversation history by keyword and return matching messages.";
    }

    @Override
    public List<ToolAction> actions() {
        return List.of(new ToolAction("search",
                "Find messages matching a keyword across the conversations you can read."));
    }

    @Override
    public String description() {
        return """
                Search conversation history by keyword. Returns matching messages with their \
                conversation id, timestamp, role and a content snippet, best match first. Use \
                this to recall what was actually said in an earlier conversation when you do \
                not know which conversation it was. \
                Required: `query` (keywords; matching is whole-word, not substring). \
                Optional: `limit` (1-%d, default %d); `includeCurrent` (true to search all of \
                the conversation you are in as well, for messages a notice says were left out \
                of this request; your own latest messages then match too). \
                Scope: your own conversations and those of any subagent beneath you. Of the \
                conversation you are in, it finds only the messages you no longer see, those \
                summarized or older than your history reaches, unless `includeCurrent` is \
                true. It does not reach conversations belonging to any other agent. In a chat \
                others read, such as a guest's or a group's, it searches only the conversation \
                you are in. \
                Timestamps are already the user's local wall-clock time in the named zone: \
                repeat them as given, and do not convert or re-express them in UTC. The \
                timestamp beside a result is when that message was written; any time \
                mentioned inside the snippet text is quoted conversation content and may \
                be stale, so prefer the timestamp when the two disagree."""
                .formatted(MAX_LIMIT, DEFAULT_LIMIT);
    }

    @Override
    public String summary() {
        return "Keyword-search the conversations you can read.";
    }

    @Override
    public Map<String, Object> parameters() {
        var props = new LinkedHashMap<String, Object>();
        props.put(PARAM_QUERY, Map.of(SchemaKeys.TYPE, SchemaKeys.STRING,
                SchemaKeys.DESCRIPTION, "Keywords to search for (required)."));
        props.put(PARAM_LIMIT, Map.of(SchemaKeys.TYPE, SchemaKeys.INTEGER,
                SchemaKeys.DESCRIPTION,
                "Maximum messages to return (1-" + MAX_LIMIT + ", default " + DEFAULT_LIMIT + ")."));
        props.put(PARAM_INCLUDE_CURRENT, Map.of(SchemaKeys.TYPE, SchemaKeys.BOOLEAN,
                SchemaKeys.DESCRIPTION,
                "Also search the messages of the current conversation still in view (default false)."));
        return Map.of(
                SchemaKeys.TYPE, SchemaKeys.OBJECT,
                SchemaKeys.PROPERTIES, props,
                SchemaKeys.REQUIRED, List.of(PARAM_QUERY));
    }

    /** Read-only. */
    @Override
    public boolean parallelSafe() { return true; }

    @Override
    public String execute(String argsJson, Agent callingAgent) {
        var args = JsonParser.parseString(argsJson).getAsJsonObject();
        if (!args.has(PARAM_QUERY) || args.get(PARAM_QUERY).isJsonNull()
                || args.get(PARAM_QUERY).getAsString().isBlank()) {
            return "Error: 'query' is required.";
        }
        var query = args.get(PARAM_QUERY).getAsString().strip();
        int limit = DEFAULT_LIMIT;
        if (args.has(PARAM_LIMIT) && !args.get(PARAM_LIMIT).isJsonNull()) {
            try {
                limit = Math.clamp(args.get(PARAM_LIMIT).getAsInt(), 1, MAX_LIMIT);
            } catch (NumberFormatException _) {
                return "Error: 'limit' must be an integer.";
            }
        }
        var include = args.get(PARAM_INCLUDE_CURRENT);
        boolean includeCurrent = include != null && include.isJsonPrimitive() && include.getAsBoolean();
        var current = ToolContext.conversationId();
        var ownerTurn = ConversationToolReach.ownerTurn();
        if (!ownerTurn && current == null) return NO_CONVERSATION_IN_PROGRESS;

        // Before the search: a rebuild that ends between the two leaves a needless line, not a false "nothing matched".
        var note = SearchIndexRebuild.state().agentNote(LuceneIndexer.Scope.CONVERSATION_MESSAGE);
        List<Long> hitIds;
        try {
            hitIds = MessageSearch.searchIds(LuceneIndexer.Scope.CONVERSATION_MESSAGE, query, LUCENE_WINDOW);
        } catch (IOException e) {
            return "Error: conversation search is unavailable (" + e.getMessage() + ").";
        }
        final var agentId = callingAgent.id;
        final int cap = limit;
        var answer = hitIds.isEmpty() ? noMatch(query)
                : Tx.run(() -> render(query, readable(hitIds, agentId, current, includeCurrent, ownerTurn), hitIds, cap));
        return note == null ? answer : answer + "\n\n" + note;
    }

    private static String noMatch(String query) {
        return "No messages matched \"" + query + "\".";
    }

    /**
     * The permission boundary: messages among {@code hitIds} owned by the caller or by
     * any agent beneath it. Ownership, not run linkage — a subagent two levels down is
     * still the caller's own work, and a conversation belonging to an unrelated agent
     * never is.
     *
     * <p>Of the current conversation, only rows its history no longer loads take part
     * ({@link ConversationService#historyStart}): those a summary covers, those before a
     * {@code /reset}, and those older than the history limit reaches. Rows the
     * context-window trim leaves out of one request cannot be known here, since the trim
     * decides per request; {@code includeCurrent} reaches them by taking in the whole
     * conversation.
     *
     * <p>On a turn others read ({@code ownerTurn} false), only rows of {@code current} take part.
     */
    private static List<Message> readable(List<Long> hitIds, Long agentId, @Nullable Long current,
                                          boolean includeCurrent, boolean ownerTurn) {
        // The caller's own question is already in this conversation and was indexed
        // before the tool ran, so without this the top hit is always the turn that
        // asked — "which conversation discussed X" answers "this one". Excluding the
        // whole conversation in view, not just that message, keeps a long thread from
        // crowding out the older ones the caller is actually looking for.
        var excluded = includeCurrent ? null : current;
        var conversation = excluded != null ? ConversationService.findById(excluded) : null;
        var historyStart = conversation != null ? ConversationService.historyStart(conversation) : null;
        @SuppressWarnings("unchecked")
        List<Message> rows = JPA.em().createQuery(READABLE_JPQL)
                .setParameter("ids", hitIds)
                .setParameter("agentIds", AgentService.subtreeIds(agentId))
                .setParameter("anyConversation", ownerTurn)
                .setParameter("onlyId", current != null ? current : NO_CONVERSATION)
                .setParameter("excludedId", excluded != null ? excluded : NO_CONVERSATION)
                .setParameter("historyStart", historyStart != null ? historyStart : NO_HISTORY_START)
                .getResultList();
        return rows;
    }

    /** Restore Lucene's relevance order, which the SQL round-trip does not preserve. */
    private static String render(String query, List<Message> rows, List<Long> order, int limit) {
        if (rows.isEmpty()) return noMatch(query);
        var byId = rows.stream().collect(Collectors.toMap(m -> m.id, Function.identity(), (_, last) -> last, HashMap::new));

        var out = order.stream()
                .map(byId::get)
                .filter(Objects::nonNull)
                .limit(limit)
                .map(m -> "- conversation %d | %s | %s: %s".formatted(
                        m.conversation.id, stamp(m.createdAt), m.role,
                        snippet(ConversationService.searchText(m.content, m.messageKind, m.metadata))))
                .toList();
        return "%d match(es) for \"%s\":%n%s".formatted(out.size(), query, String.join("\n", out));
    }

    /**
     * Wall-clock time in the operator's zone. {@code Instant.toString()} renders UTC,
     * which reads as hours adrift from the clock the operator and the assistant both
     * treat as now.
     */
    static String stamp(Instant createdAt) {
        if (createdAt == null) return "unknown time";
        var zone = TimezoneResolver.appZone();
        return STAMP_FMT.format(createdAt.atZone(zone)) + " (" + zone.getId() + ")";
    }

    private static String snippet(@Nullable String content) {
        if (content == null) return "";
        var flat = content.replace('\n', ' ').strip();
        return flat.length() <= SNIPPET_CHARS ? flat : flat.substring(0, SNIPPET_CHARS) + "…";
    }
}
