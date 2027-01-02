package controllers;

import agents.SideConversations;
import agents.SideConversations.Continuation;
import agents.ToolRegistry;
import channels.ChannelBotName;
import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.ArraySchema;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.parameters.RequestBody;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import jakarta.persistence.FlushModeType;
import jakarta.persistence.Query;
import llm.ProviderRegistry;
import llm.routing.ModelRouter;
import models.ChannelType;
import models.Conversation;
import models.Message;
import models.MessageAttachment;
import models.MessageRole;
import models.SessionCompaction;
import models.SideAnswerUsage;
import org.jspecify.annotations.Nullable;
import play.db.jpa.JPA;
import play.db.jpa.NoTransaction;
import play.mvc.Controller;
import play.mvc.SseStream;
import play.mvc.With;
import services.AttachmentService;
import services.BackgroundWork;
import services.ChatImageSizes;
import services.ConversationLinks;
import services.ConversationOutline;
import services.ConversationQueue;
import services.ConversationService;
import services.ConversationTags;
import services.ConversationTopics;
import services.ConversationTurnStream;
import services.EventLogger;
import services.InterruptedRequests;
import services.ModelOverrideResolver;
import services.SentPrompts;
import services.SideThreads;
import services.TimezoneResolver;
import services.Tx;
import services.WaitingQuestions;
import services.search.LuceneIndexer;
import services.search.MessageSearch;
import tools.CheckListTool;
import tools.JClawApiTool;
import utils.ApiResponses;
import utils.AppClock;
import utils.InListChunks;
import utils.JpqlFilter;
import utils.JsonArgs;
import utils.Strings;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static controllers.AgentAccess.Level.OPERATOR_ONLY;
import static controllers.AgentAccess.Level.OWN_ONLY;
import static utils.GsonHolder.GSON;

/**
 * CRUD and query endpoints for conversations. Extracted from ApiChatController
 * (which retains sync chat dispatch, SSE streaming, and file upload) to keep
 * each controller focused on a single responsibility.
 */
@With(AuthCheck.class)
public class ApiConversationsController extends Controller {

    private static final Gson gson = GSON;

    // OpenAI-shaped tool-call element key (the wrapping "function" object).
    private static final String KEY_FUNCTION = "function";
    // Conversation field/JSON keys reused across the filter, sort whitelist, and view mappers.
    private static final String STARRED = "starred";
    private static final String PINNED = "pinned";
    private static final String CHANNEL_TYPE = "channelType";
    private static final String AGENT_ID = "agentId";
    private static final String CREATED_AT = "createdAt";
    private static final String THINKING_MODE = "thinkingMode";
    private static final String KEY_TOOL_CALLS = "toolCalls";
    private static final String KEY_ROUND_TEXT = "roundText";
    private static final String KEY_TOOL_RESULT_STRUCTURED = "toolResultStructured";
    private static final String KEY_METADATA = "metadata";
    // Conversation.preview is @Column(length = 100), so a longer name cannot be stored.
    private static final int MAX_NAME_LENGTH = 100;

    public record ConversationView(Long id, Long agentId, String agentName, String channelType,
                                   String peerId, String createdAt, String updatedAt,
                                   long messageCount, String preview,
                                   boolean starred, boolean pinned,
                                   String modelProviderOverride, String modelIdOverride,
                                   String thinkingModeOverride,
                                   Long parentConversationId,
                                   long compactionCount,
                                   long messageRowCount,
                                   long userPromptCount,
                                   JsonArray checklist,
                                   SideConversations.Parent sideOf,
                                   Long sideInheritedThrough,
                                   List<String> tags,
                                   long linkCount,
                                   @Schema(description = "Whether a turn owns the conversation now, as the chat's Stop "
                                           + "shows")
                                   boolean running,
                                   @Schema(description = "When the running turn took the conversation (ISO-8601); "
                                           + "absent while none runs, and while a notice holds it")
                                   String runningSince,
                                   @Schema(description = "How many items of its background work are going: subagent, "
                                           + "coding and task runs running, scrape jobs waiting or running; runs its "
                                           + "own turn waits for and paused and interrupted scrape jobs are left "
                                           + "out")
                                   int backgroundGoing,
                                   @Schema(description = "How many questions wait on the operator in it: coding runs "
                                           + "asking to edit JClaw's own files and MCP servers' forms; absent while "
                                           + "none waits")
                                   Integer questionsWaiting,
                                   @Schema(description = "When the soonest of those questions lapses unanswered "
                                           + "(ISO-8601); absent while none waits")
                                   String waitingUntil,
                                   @Schema(description = "Only on GET /api/conversations/{id}")
                                   List<ConversationLinks.LinkView> links) {}

    /**
     * Documents the {@code GET /messages} response shape. The actual emission
     * uses a HashMap because several fields are conditionally absent (only
     * populated when the underlying Message column is non-null); converting
     * to a record would change the wire format from "field absent" to
     * "field: null" for those fields, which the chat-history hydrator on
     * the frontend may treat differently.
     *
     * @param id                   server message id
     * @param role                 message role ({@code user}, {@code assistant},
     *                             {@code tool}, {@code system})
     * @param content              message body text
     * @param toolCalls            assistant {@code tool_calls} JSON array
     *                             (parsed); null for non-assistant rows or
     *                             when the row had no tool calls
     * @param toolResults          {@code tool_call_id} this tool-row answers
     *                             (tool-role rows only)
     * @param toolResultStructured optional structured payload for richer UI
     *                             rendering (search-result chips etc.)
     * @param reasoning            chain-of-thought text for thinking models
     * @param roundText            what the model wrote in the round, on
     *                             that round's first tool-call row only
     * @param createdAt            ISO-8601 timestamp
     * @param usage                token-usage JSON for assistant rows
     * @param subagentRunId        when this row was produced by a subagent,
     *                             links back to the {@code SubagentRun} id
     * @param messageKind          discriminator for non-standard kinds
     *                             ({@code subagent_announce},
     *                             {@code subagent_send}, …)
     * @param metadata             kind-specific metadata object
     * @param truncated            {@code true} when the model output was
     *                             truncated; emitted only when true (JCLAW-291)
     * @param attachments          file attachments on the row
     * @param imageSizes           on the operator's page only, the size of each
     *                             image the row shows that no earlier row of the
     *                             page showed, by its address, percent-decoded;
     *                             absent when there is none
     * @param cut                  on an agent's page only, the fields cut to
     *                             {@link #MESSAGE_EXCERPT_CHARS} or left out;
     *                             absent when none was
     */
    public record MessageView(Long id, String role, String content,
                              JsonElement toolCalls, String toolResults,
                              JsonElement toolResultStructured,
                              String reasoning, String roundText, String createdAt,
                              JsonElement usage,
                              Long subagentRunId,
                              String messageKind,
                              JsonElement metadata,
                              Boolean truncated,
                              List<MessageAttachmentView> attachments,
                              Map<String, ChatImageSizes.Size> imageSizes,
                              List<String> cut) {}

    /**
     * Longest a message's content, reasoning or tool-call arguments run on an agent's page before {@link
     * Strings#truncate} cuts them. On 2026-10-27 one page of 200 rows measured 872 KB, 91% of it content.
     */
    public static final int MESSAGE_EXCERPT_CHARS = 1_000;

    /**
     * Messages on an agent's page that names no limit. Estimated on 2026-11-11 from the field lengths of every message
     * on the live instance, any 20 in a row, cut to {@link #MESSAGE_EXCERPT_CHARS}, came to at most about 36,000
     * characters.
     */
    public static final int AGENT_PAGE_DEFAULT_LIMIT = 20;

    /**
     * Longest an agent's page runs, in characters of JSON. The rows past it wait for the next page, so {@code
     * jclaw_api} never cuts a page mid-row at {@link JClawApiTool#MAX_RESPONSE_CHARS}.
     */
    public static final int AGENT_PAGE_MAX_CHARS = JClawApiTool.MAX_RESPONSE_CHARS - 5_000;

    /**
     * Per-attachment metadata surfaced to the frontend in /messages.
     *
     * @param uuid             client-facing key for the
     *                         {@code GET /api/attachments/{uuid}} download
     *                         endpoint (JCLAW-279)
     * @param originalFilename filename the user uploaded
     * @param mimeType         content type
     * @param sizeBytes        attachment size in bytes
     * @param kind             discriminator for special-rendered kinds
     *                         ({@code image}, {@code audio}, generic file)
     * @param generated        {@code true} when the attachment was produced by a
     *                         tool (e.g. image-gen) rather than user-uploaded;
     *                         the chat UI badges these (JCLAW-227)
     * @param deleted          {@code true} once removed from the workspace; the
     *                         chip shows a "deleted" marker (JCLAW-209)
     * @param generationMetadata optional generation parameters JSON, present only
     *                         for tool-generated attachments
     * @param generationJobId  optional id of the generation job the chat polls for
     *                         status; present only while a generation is in flight
     *                         (JCLAW-234)
     */
    public record MessageAttachmentView(String uuid, String originalFilename,
                                        String mimeType, long sizeBytes, String kind,
                                        boolean generated, boolean deleted,
                                        String generationMetadata, Long generationJobId) {}

    /**
     * @param queueSize      every queued message, the ones {@code pending} leaves out included
     * @param stoppable      whether the operator's Stop can stop the running turn: any turn of a conversation but an
     *                       app's (JF-197, JF-197b)
     * @param stopDropsQueue whether that Stop drops every queued message, as on a voice conversation, rather than running
     *                       the next, as on every other (JF-227)
     * @param pending        the queued messages the chat shows, in the order they run, each with its place in line
     * @param clears         how many removals ({@code /queue clear}, the Queue panel's Cancel and Clear all, a voice
     *                       barge-in over a waiting utterance) have dropped a queued message, so the chat drops its
     *                       Queued rows at once rather than holding them as it does through a hand-over (JF-227, JF-702)
     * @param running        the request the running turn answers, which the Queue panel marks; null while none runs
     *                       (JF-228)
     * @param limit          how many requests may wait; a Chat send past it is refused (JF-228 D6)
     * @param channel        the conversation's channel: only a web conversation's waiting requests are the operator's
     *                       to run, pause, move or cancel from the Queue panel
     * @param bot            the bot a Telegram or Slack conversation's messages wait on, by the name its binding
     *                       learned ({@link ChannelBotName#of}); null elsewhere, or while it is not known (JF-889)
     * @param timezone       the zone Settings shows times in ({@link TimezoneResolver#appZone}), as
     *                       {@link TimezoneResolver#browserId} gives it, which the Queue panel shows each request's sent
     *                       time in (M1 D39)
     * @param alwaysInterrupt    the Queue panel's Always interrupt for this conversation (JF-689)
     * @param answered           requests answered here, newest first, which the panel shows grayed out
     * @param answeredClearsInMs how long until they clear, as the server's clock counts it, once nothing runs or waits;
     *                           null while something does
     * @param interrupted        requests whose reply a stop cut short, newest first, kept until queued again or
     *                           dismissed
     */
    public record QueueStatusResponse(boolean busy, int queueSize, boolean stoppable, boolean stopDropsQueue,
                                      List<ConversationQueue.PendingView> pending, int clears,
                                      ConversationQueue.@Nullable RunningView running, int limit, String channel,
                                      @Nullable String bot, String timezone, boolean alwaysInterrupt,
                                      List<ConversationQueue.AnsweredView> answered, @Nullable Long answeredClearsInMs,
                                      List<InterruptedRequests.View> interrupted) {}

    /** @param turn the id the turn's {@code init} carried; omitted, the stop stops whatever runs */
    public record StopTurnRequest(@Nullable Long turn) {}

    public record StopTurnResponse(boolean stopped) {}

    private record StopTarget(String agentName, String channelType) {}

    public record StatusResponse(String status) {}

    public record DeletedCountResponse(int deleted) {}

    public record RenameRequest(String name) {}

    public record NameResponse(String name) {}

    public record TagsRequest(List<String> tags) {}

    public record TagsResponse(List<String> tags) {}

    public record LinksResponse(List<ConversationLinks.LinkView> links) {}

    /** @param label the name of the group's oldest member */
    public record GroupView(String label, int size, String lastActivity, List<Map<String, Object>> conversations) {}

    public record ModelOverrideRequest(String modelProvider, String modelId) {}

    public record ModelOverrideResponse(String modelProvider, String modelId) {}

    /**
     * GET /api/conversations — List conversations with optional filters.
     *
     * <p>The {@code name} filter does a case-insensitive substring match on
     * the conversation's preview text directly at the DB level. The previous
     * implementation pulled every LIKE-matching row into Hibernate's identity
     * map and then refined with a Java word-boundary regex — at 50k+ rows
     * with a common search term that materialized the whole match set on
     * every keystroke. Substring is the standard chat-search semantic
     * (Slack, Discord, etc.); the upside of word-boundary refinement was
     * not worth the unbounded fetch cost.
     */
    @ApiResponse(responseCode = "200", content = @Content(array = @ArraySchema(schema = @Schema(implementation = ConversationView.class))))
    @Operation(summary = "List conversations with optional channel, agent, name, peer, tag (repeat it: a conversation "
            + "carries every one), starred, pinned, side, linked, active (a turn owns it now, or background work it "
            + "started or receives is going) and full-text (q) filters, paginated")
    @AgentAccess(value = OWN_ONLY,
            reason = "the agent filter is pinned to the caller before the query runs (JCLAW-1270)")
    @SuppressWarnings("java:S107") // Play binds each query parameter of the list to an argument
    public static void listConversations(String channel, Long agentId, String name, String peer,
                                          String q, Boolean starred, Boolean pinned, Boolean side, String[] tag,
                                          Boolean linked, Boolean active, String sort, String dir, Integer limit,
                                          Integer offset) {
        flushAtCommitOnly();
        var scope = listScope(channel, agentId, name, peer, q, starred, pinned, side, tagFilter(tag), linked, active);
        if (scope == null) {
            setPaginationHeaders(0);
            renderJSON("[]");
            return;
        }

        int effectiveLimit = (limit != null && limit > 0) ? Math.min(limit, PagedJpqlQuery.MAX_LIMIT) : 20;
        int effectiveOffset = (offset != null && offset >= 0) ? offset : 0;

        // JCLAW-722: WHERE -> bind -> COUNT -> paginate assembled once, so the
        // COUNT and the SELECT can't drift apart. The COUNT drops the JOIN FETCH
        // (fetch joins are meaningless on a COUNT) but shares the WHERE + params.
        var query = PagedJpqlQuery.of(Conversation.class, "Conversation c", "c")
                .joinFetch("JOIN FETCH c.agent")
                .where(scope.where())
                .positionalParams(scope.positional());
        scope.named().forEach(query::namedParam);
        var page = query.orderBy(orderByClause(sort, dir))
                .page(effectiveOffset, effectiveLimit)
                .execute();

        setPaginationHeaders(page.total());
        renderJSON(gson.toJson(rowsOf(page.rows())));
    }

    /**
     * GET /api/conversations/groups — the linked conversations, one group per connected cluster of links and side
     * conversations, the groups with the newest activity first. Takes the list's filters, and a group is answered whole
     * when any of its members matches them. Clusters are built over the conversations the caller reaches only.
     */
    @ApiResponse(responseCode = "200", content = @Content(array = @ArraySchema(schema = @Schema(implementation = GroupView.class))))
    @Operation(summary = "List linked conversations grouped by cluster; takes the list's filters, and a group is "
            + "answered whole when any member matches")
    @AgentAccess(value = OWN_ONLY,
            reason = "clusters are built over the calling agent's conversations only; main sees every agent's")
    @SuppressWarnings("java:S2077") // the JPQL is constant fragments; every value is bound
    public static void listConversationGroups(String channel, Long agentId, String name, String peer, String q,
                                              Boolean starred, Boolean pinned, Boolean side, String[] tag) {
        flushAtCommitOnly();
        var clusters = ConversationLinks.clusters(callerReach());
        var scope = listScope(channel, agentId, name, peer, q, starred, pinned, side, tagFilter(tag), null, null);
        if (clusters.isEmpty() || scope == null) {
            renderJSON("[]");
            return;
        }
        var members = clusters.stream().flatMap(Set::stream).toList();
        var matching = new HashSet<>(InListChunks.lookup(members, chunk -> scope.bind(JPA.em().createQuery(
                        "SELECT c.id FROM Conversation c WHERE " + scope.where() + " AND c.id IN :members", Long.class))
                .setParameter("members", chunk)
                .getResultList()));
        var kept = clusters.stream().filter(cluster -> cluster.stream().anyMatch(matching::contains)).toList();
        if (kept.isEmpty()) {
            renderJSON("[]");
            return;
        }
        var conversations = InListChunks.lookup(kept.stream().flatMap(Set::stream).toList(), chunk -> JPA.em()
                .createQuery("SELECT c FROM Conversation c JOIN FETCH c.agent WHERE c.id IN :ids", Conversation.class)
                .setParameter("ids", chunk)
                .getResultList());
        var byId = HashMap.<Long, Conversation>newHashMap(conversations.size());
        conversations.forEach(c -> byId.put(c.id, c));
        var rows = HashMap.<Long, Map<String, Object>>newHashMap(conversations.size());
        var rendered = rowsOf(conversations);
        IntStream.range(0, conversations.size()).forEach(i -> rows.put(conversations.get(i).id, rendered.get(i)));
        var groups = ConversationLinks.assemble(kept, byId).stream()
                .map(g -> new GroupView(g.oldest().preview == null ? "" : g.oldest().preview, g.members().size(),
                        g.lastActivity().toString(), g.members().stream().map(c -> rows.get(c.id)).toList()))
                .toList();
        renderJSON(gson.toJson(groups));
    }

    /**
     * The list's filters as one WHERE over alias {@code c}, shared by the paged list and the groups; null when a filter
     * already rules out every row.
     */
    @SuppressWarnings("java:S107") // one argument per filter the list's query string carries
    private static @Nullable ListScope listScope(String channel, Long agentId, String name, String peer, String q,
                                                 Boolean starred, Boolean pinned, Boolean side,
                                                 ConversationTags.@Nullable Filter tags, @Nullable Boolean linked,
                                                 @Nullable Boolean active) {
        boolean hasNameFilter = name != null && !name.isBlank();

        // starred and pinned are tri-state: absent means "no constraint", which
        // is what every caller other than the /conversations page sends — the
        // chat sidebar and the command palette must keep seeing pinned rows.
        // That page asks for pinned=false in the paginated list and pinned=true
        // for the section above it, so no row can appear in both.
        var filter = new JpqlFilter()
                .eq(CHANNEL_TYPE, channel)
                .eq("agent.id", RequestPrincipal.scopedAgentId(agentId))
                .like("LOWER(preview)", hasNameFilter ? "%" + name.toLowerCase() + "%" : null)
                .like("LOWER(peerId)", peer != null && !peer.isBlank() ? "%" + peer.toLowerCase() + "%" : null)
                .eq(STARRED, starred)
                .eq(PINNED, pinned);

        // JCLAW-304: a non-blank q resolves against the CONVERSATION_MESSAGE Lucene scope to the
        // conversation ids whose messages matched, intersected with the other filters. Capped at
        // 500 matches: the IN-list grows with the cap, and an unbounded fetch would balloon the
        // generated SQL for popular keywords.
        var ftsConvIds = ftsConversationIds(q);

        // Subagent child conversations (ConversationService.TOP_LEVEL) are
        // scoped to their parent's spawn tree and surface on the dedicated
        // /subagents admin page, not in the user-facing conversation list
        // or the chat sidebar's recent feed. Filtering at the API rather
        // than the frontend keeps both consumers consistent and preserves
        // accurate pagination counts. Mirrors the JCLAW-274 follow-up that
        // hid subagents from /api/agents (commit 26e2acd).
        var dynamicWhere = filter.toWhereClause();
        var fullWhere = dynamicWhere.isEmpty()
                ? ConversationService.TOP_LEVEL
                : ConversationService.TOP_LEVEL + " AND " + dynamicWhere;
        fullWhere = fullWhere + ConversationService.sideClause(side);
        var named = new HashMap<String, Object>();
        if (tags != null) {
            if (tags.matchesNothing()) return null;
            fullWhere = fullWhere + tags.clause(named);
        }
        if (linked != null) {
            fullWhere = fullWhere + (linked ? " AND " : " AND NOT ") + ConversationLinks.linkedClause(callerReach(), named);
        }
        if (active != null) {
            var activeIds = ConversationService.activeIds(RequestPrincipal.scopedAgentId(null));
            if (active && activeIds.isEmpty()) return null;
            if (!activeIds.isEmpty()) {
                fullWhere = fullWhere + (active ? " AND c.id IN :active" : " AND c.id NOT IN :active");
                named.put("active", activeIds);
            }
        }
        if (ftsConvIds != null) {
            // Empty result set from FTS short-circuits to "no rows" — the JPQL
            // `IN (:fts)` with an empty collection would throw.
            if (ftsConvIds.isEmpty()) return null;
            fullWhere = fullWhere + " AND c.id IN (:fts)";
            named.put("fts", ftsConvIds);
        }
        return new ListScope(fullWhere, filter.paramList(), named);
    }

    /**
     * For a read that writes nothing. Hibernate's default AUTO flush walks every entity the request has loaded before
     * each query, and {@link #rowsOf} runs five queries per {@link InListChunks} chunk: on the JF-1049 seed that walk
     * was 68% of the groups call (JF-1056).
     */
    private static void flushAtCommitOnly() {
        JPA.em().setFlushMode(FlushModeType.COMMIT);
    }

    private static ConversationTags.@Nullable Filter tagFilter(String @Nullable [] tag) {
        return tag == null ? null : ConversationTags.Filter.of(Arrays.asList(tag));
    }

    private record ListScope(String where, List<Object> positional, Map<String, Object> named) {

        <Q extends Query> Q bind(Q query) {
            IntStream.range(0, positional.size()).forEach(i -> query.setParameter(i + 1, positional.get(i)));
            named.forEach(query::setParameter);
            return query;
        }
    }

    /** The conversations the caller's request reaches, for what links show, count and group. */
    private static ConversationLinks.Reach callerReach() {
        return ConversationLinks.Reach.of(RequestPrincipal.scopedAgentId(null));
    }

    /** List rows for {@code convos}, in their order, with each row's counts, tags and links fetched a chunk at a time. */
    private static List<Map<String, Object>> rowsOf(List<Conversation> convos) {
        var going = BackgroundWork.unattendedByConversation(RequestPrincipal.scopedAgentId(null));
        return InListChunks.lookup(convos, chunk -> rowsOfChunk(chunk, going));
    }

    private static List<Map<String, Object>> rowsOfChunk(List<Conversation> convos, Map<Long, Integer> going) {
        // Bulk-fetch SessionCompaction counts for the chunk in one GROUP BY pass
        // so conversationToMap doesn't fire a per-row COUNT (N+1, up to 500/call).
        // Mirrors the lastFiredAt bulk pattern in ApiTasksController.list;
        // conversations with no compactions are absent from the map (default 0).
        var convIds = convos.stream().map(c -> c.id).filter(Objects::nonNull).toList();
        Map<Long, Long> compactionCounts = Map.of();
        Map<Long, long[]> messageRows = Map.of();
        if (!convIds.isEmpty()) {
            @SuppressWarnings("unchecked")
            var rows = (List<Object[]>) JPA.em().createQuery(
                    "SELECT sc.conversation.id, COUNT(sc) FROM SessionCompaction sc "
                            + "WHERE sc.conversation.id IN :ids GROUP BY sc.conversation.id")
                    .setParameter("ids", convIds)
                    .getResultList();
            var m = HashMap.<Long, Long>newHashMap(rows.size());
            for (var row : rows) {
                m.put((Long) row[0], (Long) row[1]);
            }
            compactionCounts = m;
            @SuppressWarnings("unchecked")
            var rowCounts = (List<Object[]>) JPA.em().createQuery(
                    "SELECT m.conversation.id, COUNT(m), "
                            + "SUM(CASE WHEN m.role = :role THEN 1L ELSE 0L END) FROM Message m "
                            + "WHERE m.conversation.id IN :ids GROUP BY m.conversation.id")
                    .setParameter("ids", convIds)
                    .setParameter("role", MessageRole.USER.value)
                    .getResultList();
            var perConversation = HashMap.<Long, long[]>newHashMap(rowCounts.size());
            for (var row : rowCounts) {
                perConversation.put((Long) row[0], new long[] {(Long) row[1], ((Number) row[2]).longValue()});
            }
            messageRows = perConversation;
        }
        final var counts = compactionCounts;
        final var rowsByConversation = messageRows;
        var parents = SideConversations.parentsOf(convos);
        var tags = ConversationTags.byConversation(convIds);
        var linkCounts = ConversationLinks.linkCounts(convIds, callerReach());
        return convos.stream()
                .map(c -> {
                    var perRow = rowsByConversation.getOrDefault(c.id, new long[] {0L, 0L});
                    return conversationToMap(c, counts.getOrDefault(c.id, 0L), perRow[0], perRow[1],
                            parents.get(c.id), tags.getOrDefault(c.id, List.of()), linkCounts.getOrDefault(c.id, 0L),
                            going.getOrDefault(c.id, 0), WaitingQuestions.in(c.id));
                })
                .toList();
    }

    /**
     * JCLAW-304: resolve a {@code q} keyword to the distinct set of
     * conversation ids whose messages match. Returns {@code null} when
     * {@code q} is null/blank (caller treats null as "no FTS filter").
     * Returns an empty list when the FTS index returned no matches
     * (caller short-circuits to a zero-row response). Returns a
     * non-empty list otherwise.
     *
     * <p>The intermediate hop through {@code Message.conversation.id} is
     * a single JPQL distinct-projection — cheaper than fetching the
     * full Message rows just to read their FK.
     */
    @SuppressWarnings("java:S1168") // null vs empty-list is a deliberate tri-state: null = "no q filter"; empty = "matched nothing, render zero rows"; non-empty = "narrow" (see listConversations)
    private static @Nullable List<Long> ftsConversationIds(String q) {
        if (q == null || q.isBlank()) return null;
        ApiSearchController.noteShortIndex(LuceneIndexer.Scope.CONVERSATION_MESSAGE);
        try {
            var convIds = searchConversationIds(q);
            return convIds.isEmpty() ? List.of() : convIds;
        } catch (IOException e) {
            // FTS backend unreachable — surface as "no FTS filter" rather
            // than fail the whole list. The operator sees the equality
            // filters' result set and the absence of FTS-narrowed hits;
            // less surprising than a 500 on a search bar.
            EventLogger.warn("search", null, null,
                    "FTS lookup failed for conversations q='%s': %s"
                            .formatted(q, e.getMessage()));
            return null;
        }
    }

    /**
     * Resolve {@code q} to the conversation ids whose messages match, letting an
     * unreachable index surface as {@link IOException}.
     *
     * <p>{@link #ftsConversationIds} is the degrade-open wrapper for the listing;
     * the bulk delete calls this directly, because "no FTS constraint" would widen
     * what it destroys.
     */
    private static List<Long> searchConversationIds(String q) throws IOException {
        // A term matching more than 500 messages truncates silently, so a common
        // word under-reports conversations rather than erroring (JCLAW-1064).
        var messageIds = MessageSearch.searchIds(
                LuceneIndexer.Scope.CONVERSATION_MESSAGE, q, 500);
        if (messageIds.isEmpty()) return List.of();
        @SuppressWarnings("unchecked")
        var convIds = (List<Long>) JPA.em()
                .createQuery("SELECT DISTINCT m.conversation.id FROM Message m WHERE m.id IN :ids")
                .setParameter("ids", messageIds)
                .getResultList();
        return convIds;
    }

    /**
     * GET /api/conversations/{id} — JCLAW-171: return a single conversation row
     * in the same JSON shape as one element of {@link #listConversations}.
     * Replaces the broken pattern of asking the list endpoint for {@code ?id=N}
     * (which the list endpoint silently ignores, returning the most-recently-
     * updated row regardless of the requested id).
     */
    @SuppressWarnings("java:S2259")
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = ConversationView.class)))
    @Operation(summary = "Get a single conversation by id: one list row plus its links")
    @AgentAccess(value = OWN_ONLY,
            reason = "one conversation the calling agent owns; main reaches every agent's (JCLAW-1270)")
    public static void getConversation(Long id) {
        Conversation conversation = requireConversation(id);
        var row = new HashMap<>(rowsOf(List.of(conversation)).getFirst());
        row.put("links", ConversationLinks.linksOf(conversation, callerReach()));
        renderJSON(gson.toJson(row));
    }

    /**
     * GET /api/conversations/{id}/messages — by offset, or by a message-id cursor: {@code latest=true} is the newest
     * page, {@code before} the page just older than that message, {@code after} the rows newer than it. Every mode
     * answers oldest first.
     *
     * <p>The operator's page is the chat's and carries every row whole. An agent's page holds {@link
     * #AGENT_PAGE_DEFAULT_LIMIT} messages when it names no limit, each through {@link #cutForAgent}, and only as many as
     * fit in {@link #AGENT_PAGE_MAX_CHARS}; {@link #getMessage} returns one message whole.
     */
    @SuppressWarnings("java:S2259")
    @ApiResponse(responseCode = "200", content = @Content(array = @ArraySchema(schema = @Schema(implementation = MessageView.class))))
    @Operation(summary = "List a conversation's messages in ascending order, by offset or by a message-id cursor. "
            + "For an agent a page holds " + AGENT_PAGE_DEFAULT_LIMIT + " messages unless it names a limit, fewer when "
            + "they would run past " + AGENT_PAGE_MAX_CHARS + " characters, with each message's text cut at "
            + MESSAGE_EXCERPT_CHARS + " characters; GET /api/conversations/{id}/messages/{messageId} returns one whole")
    @AgentAccess(value = OWN_ONLY,
            reason = "one conversation the calling agent owns; main reaches every agent's (JCLAW-1270)")
    public static void getMessages(Long id, Integer limit, Integer offset,
                                   @Nullable Long before, @Nullable Long after, @Nullable Boolean latest) {
        Conversation conversation = requireConversation(id);
        if (before != null && after != null) {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST, "Pass before or after, not both.");
        }

        boolean forAgent = RequestPrincipal.isAgentOriginated();
        int defaultLimit = forAgent ? AGENT_PAGE_DEFAULT_LIMIT : 200;
        int effectiveLimit = (limit != null && limit > 0) ? Math.min(limit, 500) : defaultLimit;
        int effectiveOffset = (offset != null && offset >= 0) ? offset : 0;
        boolean newestPage = after == null && (before != null || Boolean.TRUE.equals(latest));

        long total = Message.count("conversation = ?1", conversation);
        // A cursor counts by id rather than position, so a row deleted or added meanwhile cannot shift a page.
        List<Message> messages;
        if (after != null) {
            messages = Message.find("conversation = ?1 AND id > ?2 ORDER BY id ASC", conversation, after)
                    .fetch(effectiveLimit);
        } else if (newestPage) {
            List<Message> newestFirst = before == null
                    ? Message.find("conversation = ?1 ORDER BY id DESC", conversation).fetch(effectiveLimit)
                    : Message.find("conversation = ?1 AND id < ?2 ORDER BY id DESC", conversation, before)
                            .fetch(effectiveLimit);
            messages = newestFirst.reversed();
        } else {
            // By id, as the cursors read: a background notice a later turn read keeps the place it arrived in (JF-206).
            messages = Message.find("conversation = ?1 ORDER BY id ASC", conversation)
                    .from(effectiveOffset).fetch(effectiveLimit);
        }

        setPaginationHeaders(total);

        // JCLAW-806: bulk-fetch this page's attachments in one IN-clause query and
        // group by message id, instead of touching m.attachments lazily per row
        // (a PersistentBag init per message = N+1, up to 500/page). A LEFT JOIN
        // FETCH on the to-many collection can't be combined with from()/fetch()
        // pagination (Hibernate HHH000104 in-memory pagination), so the separate
        // bulk-fetch-then-group is the safe shape. Mirrors the compactionCounts bulk-group in rowsOfChunk.
        var attachmentsByMessage = attachmentsForMessages(messages);
        var rows = messages.stream()
                .map(m -> messageToMap(m, attachmentsByMessage.getOrDefault(m.id, List.of())))
                .toList();

        if (!forAgent) {
            var sizes = new ChatImageSizes(conversation.agent);
            IntStream.range(0, rows.size()).forEach(i -> {
                var shown = sizes.shownBy(messages.get(i), attachmentsByMessage.getOrDefault(messages.get(i).id, List.of()));
                if (!shown.isEmpty()) rows.get(i).put("imageSizes", shown);
            });
            renderJSON(gson.toJson(rows));
        }
        var page = agentPage(rows, newestPage);
        String rest;
        if (newestPage) {
            rest = "before=" + page.firstId();
        } else if (after != null) {
            rest = "after=" + page.lastId();
        } else {
            rest = "offset=" + (effectiveOffset + page.rows().size());
        }
        var note = agentNote(conversation.id, page, rest);
        if (note != null) {
            response.setHeader(RequestPrincipal.AGENT_NOTE_HEADER, note);
        }
        renderJSON("[" + String.join(",", page.rows()) + "]");
    }

    /**
     * GET /api/conversations/{id}/messages/{messageId} — one message whole, which an agent's page may carry cut.
     * A message of another conversation is not found here, so a reachable conversation's id reaches no other's rows.
     */
    @SuppressWarnings("java:S2259")
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = MessageView.class)))
    @Operation(summary = "Get one message of a conversation whole")
    @AgentAccess(value = OWN_ONLY,
            reason = "one message of a conversation the calling agent owns; main reaches every agent's (JCLAW-1270)")
    public static void getMessage(Long id, Long messageId) {
        Conversation conversation = requireConversation(id);
        Message message = messageId == null ? null
                : Message.find("conversation = ?1 AND id = ?2", conversation, messageId).first();
        if (message == null) {
            ApiResponses.error(404, ApiResponses.NOT_FOUND,
                    "Message " + messageId + " not found in conversation " + id + ".");
            throw ApiResponses.unreachable();
        }
        renderJSON(gson.toJson(messageToMap(message,
                attachmentsForMessages(List.of(message)).getOrDefault(message.id, List.of()))));
    }

    /**
     * An agent's page as {@link #agentPage} builds it.
     *
     * @param rows     each row's JSON, oldest first
     * @param cutIds   the ids of the rows on the page that were cut
     * @param firstId  the oldest row's id, null on an empty page
     * @param lastId   the newest row's id, null on an empty page
     * @param heldBack the rows fetched that did not fit
     */
    private record AgentPage(List<String> rows, List<Long> cutIds, @Nullable Long firstId, @Nullable Long lastId,
                             int heldBack) {}

    /**
     * Each row through {@link #cutForAgent}, then as many as fit in {@link #AGENT_PAGE_MAX_CHARS}, counted from the end
     * paging goes on from: the newest of a {@code before} or {@code latest} page and the oldest of any other, so the
     * page's first or last id leads to the rows left out.
     */
    private static AgentPage agentPage(List<HashMap<String, Object>> rows, boolean keepNewest) {
        int n = rows.size();
        var json = new String[n];
        var cut = new boolean[n];
        IntStream.range(0, n).forEach(i -> {
            cut[i] = cutForAgent(rows.get(i));
            json[i] = gson.toJson(rows.get(i));
        });
        // The brackets, then each row and the comma before it. The first row always goes, so a page always moves on.
        int chars = 2;
        int kept = 0;
        while (kept < n) {
            int next = json[keepNewest ? n - 1 - kept : kept].length() + (kept > 0 ? 1 : 0);
            if (kept > 0 && chars + next > AGENT_PAGE_MAX_CHARS) break;
            chars += next;
            kept++;
        }
        int from = keepNewest ? n - kept : 0;
        var cutIds = IntStream.range(from, from + kept).filter(i -> cut[i]).mapToObj(i -> (Long) rows.get(i).get("id")).toList();
        return new AgentPage(List.of(json).subList(from, from + kept), cutIds,
                kept > 0 ? (Long) rows.get(from).get("id") : null,
                kept > 0 ? (Long) rows.get(from + kept - 1).get("id") : null,
                n - kept);
    }

    /**
     * Cut one row for an agent's page: its content, reasoning, round text and each tool call's arguments to {@link
     * #MESSAGE_EXCERPT_CHARS} by {@link Strings#truncate}. A structured result or metadata whose JSON runs longer
     * would no longer parse once cut, so it is left out. {@code cut} names each field cut or left out, and is absent
     * when none was.
     *
     * @return whether anything was cut or left out
     */
    private static boolean cutForAgent(Map<String, Object> row) {
        var cut = new ArrayList<String>();
        for (var key : List.of("content", "reasoning", KEY_ROUND_TEXT)) {
            if (row.get(key) instanceof String text && text.length() > MESSAGE_EXCERPT_CHARS) {
                row.put(key, Strings.truncate(text, MESSAGE_EXCERPT_CHARS));
                cut.add(key);
            }
        }
        if (row.get(KEY_TOOL_CALLS) instanceof JsonArray calls && cutArguments(calls)) {
            cut.add(KEY_TOOL_CALLS);
        }
        for (var key : List.of(KEY_TOOL_RESULT_STRUCTURED, KEY_METADATA)) {
            if (row.get(key) instanceof JsonElement value && value.toString().length() > MESSAGE_EXCERPT_CHARS) {
                row.remove(key);
                cut.add(key);
            }
        }
        if (cut.isEmpty()) return false;
        row.put("cut", cut);
        return true;
    }

    /** Cut each call's {@code function.arguments} longer than {@link #MESSAGE_EXCERPT_CHARS}; whether any was. */
    private static boolean cutArguments(JsonArray calls) {
        boolean cut = false;
        for (var call : calls) {
            if (!call.isJsonObject() || !(call.getAsJsonObject().get(KEY_FUNCTION) instanceof JsonObject fn)) continue;
            var arguments = fn.get("arguments");
            if (arguments == null || arguments.isJsonNull()) continue;
            var text = arguments.isJsonPrimitive() ? arguments.getAsString() : arguments.toString();
            if (text.length() > MESSAGE_EXCERPT_CHARS) {
                fn.addProperty("arguments", Strings.truncate(text, MESSAGE_EXCERPT_CHARS));
                cut = true;
            }
        }
        return cut;
    }

    /**
     * The note {@code jclaw_api} shows the model above an agent's page: which messages were cut and where each comes
     * whole, and how the rows that did not fit are reached. Null when neither applies.
     *
     * @param rest the query that reaches the rows left out, e.g. {@code after=42}
     */
    private static @Nullable String agentNote(Long conversationId, AgentPage page, String rest) {
        var notes = new ArrayList<String>();
        var cutIds = page.cutIds();
        if (!cutIds.isEmpty()) {
            var which = cutIds.size() == 1
                    ? "Message " + cutIds.getFirst() + " is"
                    : "Messages " + String.join(", ", cutIds.stream().map(String::valueOf).toList()) + " are";
            notes.add("%s cut at %d characters; GET /api/conversations/%d/messages/{messageId} returns one whole."
                    .formatted(which, MESSAGE_EXCERPT_CHARS, conversationId));
        }
        if (page.heldBack() > 0) {
            int held = page.rows().size();
            notes.add("This page holds %d of %d messages, as many as fit in %d characters; the rest come with %s."
                    .formatted(held, held + page.heldBack(), AGENT_PAGE_MAX_CHARS, rest));
        }
        return notes.isEmpty() ? null : String.join(" ", notes);
    }

    /**
     * One message's token usage, for a chat that totals a conversation's cost without loading every row.
     *
     * @param id    the message id
     * @param usage the token-usage JSON the message carries, as {@link MessageView#usage()}
     */
    public record MessageUsageView(Long id, JsonElement usage) {}

    /** GET /api/conversations/{id}/usage — the usage of every message that has one, oldest first. */
    @ApiResponse(responseCode = "200", content = @Content(array = @ArraySchema(schema = @Schema(implementation = MessageUsageView.class))))
    @Operation(summary = "List the token usage of a conversation's messages, optionally only those before a message")
    @AgentAccess(value = OPERATOR_ONLY, reason = "the chat's cost meter; an agent has each message's usage from /messages")
    public static void getUsage(Long id, @Nullable Long before) {
        Conversation conversation = requireConversation(id);
        List<Message> rows = before == null
                ? Message.find("conversation = ?1 AND usageJson IS NOT NULL ORDER BY id ASC", conversation).fetch()
                : Message.find("conversation = ?1 AND usageJson IS NOT NULL AND id < ?2 ORDER BY id ASC",
                        conversation, before).fetch();
        renderJSON(gson.toJson(rows.stream()
                .map(m -> new MessageUsageView(m.id, JsonParser.parseString(m.usageJson)))
                .toList()));
    }

    /**
     * One summary stored for a conversation's older rows, as the operator audits it.
     *
     * @param rows   how many rows it summarized
     * @param status {@code live} while the prompt carries it, {@code merged} once folded into {@code mergedIntoId}, and
     *               {@code reset} once a later {@code /reset} set it aside, as
     *               {@link SessionCompaction#findLive} decides
     */
    public record CompactionView(Long id, int rows, int summaryTokens, String model, String summary, String compactedAt,
                                 @Nullable String coversFrom, @Nullable String coversTo, @Nullable Long mergedIntoId,
                                 String status) {}

    /** GET /api/conversations/{id}/compactions — every summary stored for the conversation, in the order written. */
    @ApiResponse(responseCode = "200", content = @Content(array = @ArraySchema(schema = @Schema(implementation = CompactionView.class))))
    @Operation(summary = "List every summary stored for a conversation's older messages, merged and set-aside ones "
            + "included, in the order they were written")
    @AgentAccess(value = OPERATOR_ONLY,
            reason = "the operator's audit of a conversation's summaries; an agent reads its live ones in its prompt")
    public static void getCompactions(Long id) {
        Conversation conversation = requireConversation(id);
        List<SessionCompaction> rows = SessionCompaction.find(
                "conversation = ?1 ORDER BY compactedAt ASC, id ASC", conversation).fetch();
        renderJSON(gson.toJson(rows.stream().map(s -> compactionView(s, conversation)).toList()));
    }

    /**
     * GET /api/conversations/{id}/outline — the operator's prompts and the topics they fall under, for the chat's outline
     * beside the conversation. {@code shown} says the chat shows the outline, which starts summarizing any part due
     * (JF-691), so the answer can already say a summary runs. An {@code If-None-Match} naming the outline's current
     * {@code ETag} is answered 304 without reading the rows.
     */
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = ConversationOutline.Outline.class)))
    @ApiResponse(responseCode = "304", description = "The outline is unchanged since the ETag sent in If-None-Match")
    @Operation(summary = "Outline a conversation: how many rows it holds, each of the operator's prompts with its row, "
            + "when it was sent and its first line, and the topics a summary model named over them")
    @AgentAccess(value = OPERATOR_ONLY,
            reason = "the chat's outline beside the conversation; an agent reads the rows themselves from /messages")
    public static void getOutline(Long id, boolean shown) {
        Conversation conversation = requireConversation(id);
        try {
            ConversationTopics.nudge(conversation.id, shown);
        } catch (RuntimeException e) {
            // The outline reads the same without the summary it could not start, so the chat still shows it.
            EventLogger.warn("outline", null, null, "Checking the outline of conversation %d failed: %s"
                    .formatted(conversation.id, e.getMessage()));
        }
        var version = ConversationOutline.version(conversation);
        response.setHeader("ETag", version);
        // The chat sends its tag itself; a browser's stored copy would only keep the operator's prompts on disk.
        response.setHeader("Cache-Control", "no-store");
        var asked = request.headers.get("if-none-match");
        if (asked != null && names(asked.value(), version)) notModified();
        renderJSON(gson.toJson(ConversationOutline.of(conversation)));
    }

    /** GET /api/conversations/{id}/prompts — what the operator sent here, for the chat's message box to bring back. */
    @ApiResponse(responseCode = "200",
            content = @Content(array = @ArraySchema(schema = @Schema(implementation = SentPrompts.SentPrompt.class))))
    @Operation(summary = "List the newest 100 messages the operator sent in a conversation, whole, the newest first and "
            + "those still waiting in its queue included")
    @AgentAccess(value = OPERATOR_ONLY,
            reason = "the history behind the chat's message box; an agent reads the rows themselves from /messages")
    public static void getSentPrompts(Long id) {
        Conversation conversation = requireConversation(id);
        response.setHeader("Cache-Control", "no-store");
        renderJSON(gson.toJson(SentPrompts.of(conversation)));
    }

    /** Whether an {@code If-None-Match} list names {@code tag}, compared weakly as RFC 9110 has it. */
    private static boolean names(String ifNoneMatch, String tag) {
        for (var listed : ifNoneMatch.split(",")) {
            var t = listed.strip();
            if (t.equals("*") || (t.startsWith("W/") ? t.substring(2) : t).equals(tag)) return true;
        }
        return false;
    }

    /**
     * A conversation's {@code /btw} thread (JF-213).
     *
     * @param limit     how many exchanges the thread keeps before the oldest goes
     * @param exchanges the side questions and their answers, oldest first
     */
    public record SideThreadView(int limit, List<SideThreads.Exchange> exchanges) {}

    /** GET /api/conversations/{id}/btw — the side questions asked in the conversation with {@code /btw}, and answers. */
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = SideThreadView.class)))
    @Operation(summary = "Get the side questions asked in a conversation with /btw and their answers, oldest first; "
            + "they are held in memory, so the thread is empty after a restart")
    @AgentAccess(value = OPERATOR_ONLY,
            reason = "the operator's /btw panel on the chat page; /btw itself is the operator's alone")
    public static void getSideThread(Long id) {
        requireConversation(id);
        renderJSON(gson.toJson(new SideThreadView(SideThreads.limit(), SideThreads.of(id))));
    }

    /**
     * GET /api/conversations/{id}/sides — the side conversations {@code /side} started from it (JF-233), in the order the
     * operator gave the list, newest first until then (JF-692).
     */
    @ApiResponse(responseCode = "200", content = @Content(array = @ArraySchema(schema = @Schema(implementation = SideConversations.Side.class))))
    @Operation(summary = "List the side conversations started from a conversation with /side, in the order the "
            + "operator gave the list, newest first until then, each running, answered, included or failed with its "
            + "reason")
    @AgentAccess(value = OPERATOR_ONLY,
            reason = "the operator's Side list on the chat page; /side itself is the operator's alone")
    public static void getSides(Long id) {
        requireConversation(id);
        renderJSON(gson.toJson(SideConversations.list(id)));
    }

    /**
     * One {@code /btw} side answer's token usage (JF-729), which the chat's cost meter and the conversation page add to
     * the replies'.
     *
     * @param id    the usage row's id: a side answer has no message
     * @param usage the token-usage JSON, as {@link MessageUsageView#usage()}, naming and priced on the model that
     *              answered
     */
    public record SideAnswerUsageView(Long id, JsonElement usage) {}

    /** GET /api/conversations/{id}/btw/usage — the usage of every side answer the conversation paid for, oldest first. */
    @ApiResponse(responseCode = "200", content = @Content(array = @ArraySchema(schema = @Schema(implementation = SideAnswerUsageView.class))))
    @Operation(summary = "List the token usage of the side questions answered in a conversation with /btw, oldest "
            + "first; unlike the answers, it is saved, so a restart or a dismiss leaves it")
    @AgentAccess(value = OPERATOR_ONLY,
            reason = "the chat's cost meter and the conversation page; /btw itself is the operator's alone")
    public static void getSideAnswerUsage(Long id) {
        Conversation conversation = requireConversation(id);
        List<SideAnswerUsage> rows = SideAnswerUsage.find("conversation = ?1 ORDER BY id ASC", conversation).fetch();
        renderJSON(gson.toJson(rows.stream()
                .map(u -> new SideAnswerUsageView(u.id, JsonParser.parseString(u.usageJson)))
                .toList()));
    }

    /**
     * DELETE /api/conversations/{id}/btw — clear the conversation's {@code /btw} thread, on every open chat page, and
     * answer the empty thread. The conversation itself is untouched, so a side question still being answered keeps its
     * answer.
     */
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = SideThreadView.class)))
    @Operation(summary = "Clear the side questions asked in a conversation with /btw; the conversation is untouched")
    @AgentAccess(value = OPERATOR_ONLY,
            reason = "the operator's /btw panel on the chat page; /btw itself is the operator's alone")
    public static void dismissSideThread(Long id) {
        requireConversation(id);
        SideThreads.dismiss(id);
        renderJSON(gson.toJson(new SideThreadView(SideThreads.limit(), List.of())));
    }

    /**
     * A {@code /btw} exchange continued as a side conversation (JF-693).
     *
     * @param sideId the side conversation it was continued as
     * @param thread the conversation's {@code /btw} thread now, the exchange marked with {@code sideId}
     */
    public record SideContinuationView(long sideId, SideThreadView thread) {}

    /**
     * POST /api/conversations/{id}/btw/{exchangeId}/side — continue a {@code /btw} exchange as a side conversation
     * ({@link SideConversations#continueExchange}). 404 when the conversation was deleted or its thread no longer holds
     * the exchange, 409 when the conversation did not start in Chat.
     */
    @NoTransaction
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = SideContinuationView.class)))
    @Operation(summary = "Continue a side question asked with /btw as a side conversation, which starts from this "
            + "conversation's messages followed by that question and its answer and runs no turn; an exchange already "
            + "continued answers the side it was continued as")
    @AgentAccess(value = OPERATOR_ONLY,
            reason = "the operator's /btw panel on the chat page; /btw and /side are the operator's alone")
    public static void continueSideAnswer(Long id, Long exchangeId) {
        // The page shows a refusal's message under the exchange, which Play's own 404 page would not give it.
        Conversation conversation = null;
        if (id != null) {
            conversation = Tx.run(() -> ConversationService.findById(id) == null ? null : requireConversation(id));
        }
        if (conversation == null) {
            ApiResponses.error(404, ApiResponses.NOT_FOUND, SideConversations.GONE);
            throw ApiResponses.unreachable();
        }
        if (exchangeId == null) {
            ApiResponses.error(404, ApiResponses.NOT_FOUND, SideConversations.NOT_HELD);
            throw ApiResponses.unreachable();
        }
        if (conversation.agent.serviceAgent) {
            ApiResponses.error(409, ApiResponses.SIDES_READ_ONLY, SideConversations.SERVICE_AGENT);
            throw ApiResponses.unreachable();
        }
        switch (SideConversations.continueExchange(conversation.agent, conversation, exchangeId)) {
            case Continuation.Continued(var sideId) -> renderJSON(gson.toJson(new SideContinuationView(sideId,
                    new SideThreadView(SideThreads.limit(), SideThreads.of(id)))));
            case Continuation.Refused(var refusal) -> {
                if (refusal == SideConversations.Refusal.NOT_CHATS_OWN) {
                    ApiResponses.error(409, ApiResponses.CONFLICT, refusal.message);
                }
                ApiResponses.error(404, ApiResponses.NOT_FOUND, refusal.message);
            }
        }
    }

    private static CompactionView compactionView(SessionCompaction s, Conversation conversation) {
        var setAside = conversation.contextSince != null && !s.compactedAt.isAfter(conversation.contextSince);
        String status;
        if (s.mergedIntoId != null) status = "merged";
        else status = setAside ? "reset" : "live";
        return new CompactionView(s.id, s.turnCount, s.summaryTokens, s.model, s.summary, s.compactedAt.toString(),
                s.coversFrom != null ? s.coversFrom.toString() : null, s.coversTo != null ? s.coversTo.toString() : null,
                s.mergedIntoId, status);
    }

    /**
     * JCLAW-806: one IN-clause query for every {@link MessageAttachment} on the
     * given page of messages, grouped into {@code messageId -> attachments}
     * (id-ascending, matching the entity's {@code @OrderBy}). Messages with no
     * attachments are simply absent from the map. Returns an empty map for an
     * empty page.
     */
    private static Map<Long, List<MessageAttachment>> attachmentsForMessages(List<Message> messages) {
        var msgIds = messages.stream().map(m -> m.id).filter(Objects::nonNull).toList();
        if (msgIds.isEmpty()) return Map.of();
        List<MessageAttachment> rows = JPA.em().createQuery(
                "SELECT a FROM MessageAttachment a WHERE a.message.id IN :ids ORDER BY a.id ASC",
                MessageAttachment.class)
                .setParameter("ids", msgIds)
                .getResultList();
        return rows.stream().collect(Collectors.groupingBy(a -> a.message.id, Collectors.toUnmodifiableList()));
    }

    private static HashMap<String, Object> messageToMap(Message m, List<MessageAttachment> attachments) {
        var map = new HashMap<String, Object>();
        map.put("id", m.id);
        map.put("role", m.role);
        map.put("content", m.content);
        // JCLAW-170: enrich each persisted tool call with the registry's
        // current {@code icon} hint so the chat UI can render historical
        // tool-call rows without maintaining a client-side name→icon
        // mapping. Parsed to a JsonArray so the enriched payload lands
        // as a real array in the response (not a stringified nested JSON).
        map.put(KEY_TOOL_CALLS, enrichToolCallsWithIcons(m.toolCalls));
        map.put("toolResults", m.toolResults);
        if (m.toolResultStructured != null) {
            map.put(KEY_TOOL_RESULT_STRUCTURED, JsonParser.parseString(m.toolResultStructured));
        }
        // Include reasoning text so the collapsible thinking bubble
        // re-renders identically after a conversation reload. Null for
        // assistant turns without thinking and for user/tool rows.
        if (m.reasoning != null) map.put("reasoning", m.reasoning);
        if (m.roundText != null) map.put(KEY_ROUND_TEXT, m.roundText);
        map.put(CREATED_AT, m.createdAt.toString());
        if (m.usageJson != null) {
            map.put("usage", JsonParser.parseString(m.usageJson));
        }
        // JCLAW-267: marker for inline-mode subagent runs. The chat UI
        // folds consecutive messages sharing this id into a single
        // collapsible nested-turn block. Null for every non-inline-
        // subagent row (the dominant case) and omitted from the wire
        // shape so the frontend's `m.subagentRunId` test stays falsy.
        if (m.subagentRunId != null) {
            map.put("subagentRunId", m.subagentRunId);
        }
        // JCLAW-270: surface async-spawn announce metadata. The chat UI
        // switches to the structured-card render path whenever
        // {@code messageKind} is set; {@code metadata} carries the
        // kind-specific JSON payload (e.g. {runId, label, status,
        // reply, childConversationId} for "subagent_announce"). Both
        // fields are omitted entirely when null so the dominant
        // non-announce path stays small on the wire.
        if (m.messageKind != null) {
            map.put("messageKind", m.messageKind);
            if (m.metadata != null) {
                map.put(KEY_METADATA, JsonParser.parseString(m.metadata));
            }
        }
        // JCLAW-291: model-output truncation flag. Surfaced only when true
        // so the dominant non-truncated row stays small on the wire.
        if (m.truncated) {
            map.put("truncated", Boolean.TRUE);
        }
        // JCLAW-279: surface attachment metadata so the chat UI can render
        // download chips on conversation reload. JCLAW-806: sourced from the
        // page-level bulk fetch (see attachmentsForMessages) rather than the
        // lazy m.attachments bag, so this stays N+1-free.
        if (!attachments.isEmpty()) {
            map.put("attachments", AttachmentService.toViews(attachments));
        }
        return map;
    }

    /**
     * GET /api/conversations/{id}/queue
     */
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = QueueStatusResponse.class)))
    @Operation(summary = "Get the busy flag, whether Stop applies, and the queued messages for a conversation")
    @AgentAccess(value = OWN_ONLY,
            reason = "the queue of one conversation the calling agent owns, its queued messages included; "
                    + "main reaches every agent's (JCLAW-1270)")
    public static void getQueueStatus(Long id) {
        // Loaded rather than read straight off the id: the queue is keyed by conversation id
        // alone, so without this an agent could read another agent's queued messages (JCLAW-1270).
        var conversation = requireConversation(id);
        var queue = ConversationQueue.snapshot(id, conversation.channelType);
        var web = ChannelType.WEB.value.equals(conversation.channelType);
        renderJSON(gson.toJson(new QueueStatusResponse(queue.busy(), queue.queueSize(), queue.stoppable(),
                queue.stopDropsQueue(), queue.pending(), queue.clears(), queue.running(), queue.limit(),
                conversation.channelType, ChannelBotName.of(conversation),
                TimezoneResolver.browserId(TimezoneResolver.appZone()),
                web && conversation.alwaysInterrupt,
                web ? queue.answered() : List.of(), web ? queue.answeredClearsInMs() : null,
                web ? InterruptedRequests.list(id) : List.of())));
    }

    /** GET /api/conversations/{id}/background-work */
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = BackgroundWork.Listing.class)))
    @Operation(summary = "List a conversation's background work: its subagent and coding runs, scrape jobs and task "
            + "runs, those not yet ended and those ended in the last ten minutes, each with its status, elapsed time and "
            + "a one-line outcome")
    @AgentAccess(value = OWN_ONLY,
            reason = "the work of one conversation the calling agent owns, leaving out any item another agent owns; "
                    + "main reaches every agent's")
    public static void getBackgroundWork(Long id) {
        var conversation = requireConversation(id);
        renderJSON(gson.toJson(BackgroundWork.of(conversation, AppClock.now(), RequestPrincipal.scopedAgentId(null))));
    }

    /**
     * POST /api/conversations/{id}/stop — the chat's Stop button (GH-12). Cancels the in-flight turn at once, and the next
     * queued message takes the conversation, or with none queued the conversation is released, so the next send starts a
     * fresh run instead of being queued behind a turn that only notices the stop later (JF-227). A request the turn is
     * still writing first gets its stop marker, once it commits, and a send made meanwhile waits behind it (JF-225). On a
     * Telegram, Slack or WhatsApp conversation the person who sent the stopped message is told (JF-197b). On a voice
     * conversation it drops the utterances queued behind the turn: the operator speaking there stopped, and voice mode
     * listens again at once for what they say next (JF-222, JF-702). An app conversation has no Stop: 400.
     *
     * <p>A body naming the {@code turn} the page shows stops only that turn: once it has ended, the stop answers
     * {@code stopped:false} and changes nothing, whatever runs now (JF-226).
     */
    @RequestBody(content = @Content(schema = @Schema(implementation = StopTurnRequest.class)))
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = StopTurnResponse.class)))
    @Operation(summary = "Stop the turn running in a conversation")
    @AgentAccess(value = OPERATOR_ONLY, reason = "the operator's chat Stop button")
    @NoTransaction
    public static void stopTurn(Long id) {
        var body = JsonBodyReader.readJsonBody();
        var turn = body != null ? JsonArgs.optLong(body, "turn") : null;
        // No request transaction: the stop marker must commit before the stop releases the conversation.
        var target = Tx.run(() -> {
            var conversation = requireConversation(id);
            if (!ConversationQueue.operatorStoppable(conversation.channelType)) {
                badRequest();
            }
            return new StopTarget(conversation.agent.name, conversation.channelType);
        });
        var channelType = target.channelType();
        var pending = ConversationQueue.getQueueSize(id);
        var stopped = ConversationQueue.stopOperatorTurn(id, channelType, true, turn)
                == ConversationQueue.OperatorStop.STOPPED;
        if (stopped) {
            EventLogger.info("queue", target.agentName(), channelType,
                    "Stopped the turn in conversation %d, %s %d pending message(s)".formatted(id,
                            ConversationQueue.stopDropsQueue(channelType) ? "dropped" : "kept", pending));
        }
        renderJSON(gson.toJson(new StopTurnResponse(stopped)));
    }

    /**
     * GET /api/conversations/{id}/stream — every turn the conversation runs, live, as SSE (JF-201): the chat stream's
     * frames, each with an {@code id:} line, from {@link ConversationTurnStream}, the turn's {@code init} also carrying
     * its {@code startedAt} and its {@code turn}, the id the page's Stop names (JF-226). A client gets what it missed of the turn in progress first, after the last id it names,
     * with the deltas merged. When frames it cannot have are gone (dropped, or an id merged into a later frame), a
     * {@code resync} frame stands where they were, after the turn's {@code init} when that precedes them: the client
     * reloads the conversation's rows and rebuilds the turn from that {@code init} and the frames after the resync. The
     * id comes in the {@code Last-Event-ID} header an EventSource sends on reconnect, or in the {@code lastEventId}
     * parameter, since a new EventSource cannot set headers; the header wins. With {@code caughtUp=true}, a
     * {@code caught_up} frame with no id comes after what the client missed and before the first live frame. Between
     * and within turns, a {@code rows} frame says rows were saved that no turn's frames carry, and a {@code queue}
     * frame that the conversation's queue changed; neither has an id or is sent again on a reconnect.
     *
     * <p>{@code @NoTransaction}: the subscription lasts as long as the page stays open, and the request's
     * transaction would hold a connection for all of it.
     */
    @NoTransaction
    @AgentAccess(OPERATOR_ONLY)
    public static void stream(Long id, @Nullable String lastEventId, boolean caughtUp) {
        Tx.run(() -> requireConversation(id));
        var header = request.headers.get("last-event-id");
        var lastSeen = parseEventId(header != null ? header.value() : lastEventId);
        // Heartbeat well inside the fork's 30 s QUIC idle window, as the chat stream does (JCLAW-1204).
        SseStream sse = openSSE().heartbeat(Duration.ofSeconds(15)).timeout(Duration.ofHours(24));
        // The fork sends the response headers with the first chunk, so without this the browser's open event waits for a heartbeat.
        sse.sendComment("open");
        sse.onClose(ConversationTurnStream.subscribe(id, lastSeen, new SseSink(sse), caughtUp));
        // A delete committed since the check above may have run its forget before this subscribe, which would then keep
        // the stream open until its 24 h timeout.
        if (Tx.run(() -> ConversationService.findById(id)) == null) sse.close();
        await(sse.completion());
    }

    /** An id that is not a number names no frame, so the client is treated as having seen none. */
    private static @Nullable Long parseEventId(@Nullable String raw) {
        if (raw == null || raw.isBlank()) return null;
        try {
            return Long.parseLong(raw.strip());
        } catch (NumberFormatException _) {
            return null;
        }
    }

    private record SseSink(SseStream sse) implements ConversationTurnStream.Sink {
        @Override
        public void write(byte[] event) {
            sse.sendRaw(event);
        }

        @Override
        public void close() {
            sse.close();
        }
    }

    /**
     * DELETE /api/conversations/{id}/messages/{mid} — Remove a single message
     * from a conversation. Returns 404 when either the conversation or message
     * is missing, and 400 when the message belongs to a different conversation
     * (prevents a spoofed path from deleting a foreign message even if the
     * mid were somehow known).
     */
    @SuppressWarnings("java:S2259")
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = StatusResponse.class)))
    @AgentAccess(value = OPERATOR_ONLY, reason = "destructive history deletion")
    @NoTransaction
    public static void deleteMessage(Long id, Long mid) {
        // No request transaction: the delete commits before the side whose included answer it held is read again.
        Tx.run(() -> {
            requireConversation(id);
            Message message = ConversationService.findMessageById(mid);
            if (message == null) {
                notFound();
                throw ApiResponses.unreachable();
            }
            if (message.conversation == null || !message.conversation.id.equals(id)) {
                badRequest();
            }
        });
        ConversationService.deleteMessage(mid);
        renderJSON(gson.toJson(new StatusResponse("deleted")));
    }

    /**
     * DELETE /api/conversations/{id}
     */
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = StatusResponse.class)))
    @AgentAccess(value = OPERATOR_ONLY, reason = "destructive history deletion")
    public static void deleteConversation(Long id) {
        requireConversation(id);
        ConversationService.deleteByIds(List.of(id));
        renderJSON(gson.toJson(new StatusResponse("deleted")));
    }

    /**
     * DELETE /api/conversations — Bulk delete.
     *
     * <p>Two body shapes:
     * <ul>
     *   <li>{@code {"ids": [1, 2, 3]}} — delete the listed ids.</li>
     *   <li>{@code {"filter": {"channel": "...", "agentId": ..., "name": "...",
     *       "peer": "...", "starred": true, "side": true, "q": "..."}}} — delete every row
     *       matching the filter, using the same predicates as the listing
     *       endpoint, {@code q} included: the page quotes a filtered count in
     *       its confirm dialog, so every key it can filter by has to narrow the
     *       delete too. Each field is optional; an empty filter object matches
     *       every conversation the list would show, mirroring the no-filter
     *       semantic of GET /api/conversations. Pinned conversations, and those
     *       {@link ConversationService#activeIds} names, are never in scope (see
     *       {@link ConversationService#deleteByFilter}).</li>
     * </ul>
     *
     * <p>Rejects with 400 when neither shape is present — guards against an
     * accidental empty-body DELETE wiping the entire table without an
     * explicit "filter" intent from the caller. A {@code starred} or
     * {@code side} that is not a JSON boolean is a 400 too, and deletes nothing.
     */
    @SuppressWarnings("java:S2259")
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = DeletedCountResponse.class)))
    @AgentAccess(value = OPERATOR_ONLY, reason = "destructive bulk history deletion -- wipes conversations")
    public static void deleteConversations() {
        var body = JsonBodyReader.readJsonBody();
        if (body == null) {
            badRequest();
            throw ApiResponses.unreachable();
        }

        if (body.has("ids")) {
            var idList = body.getAsJsonArray("ids").asList().stream().map(JsonElement::getAsLong).toList();
            if (idList.isEmpty()) {
                renderJSON(gson.toJson(new DeletedCountResponse(0)));
                return;
            }
            int deleted = ConversationService.deleteByIds(idList);
            renderJSON(gson.toJson(new DeletedCountResponse(deleted)));
            return;
        }

        if (body.has("filter")) {
            var f = body.getAsJsonObject("filter");
            String channel = stringField(f, "channel");
            Long agentId = longField(f, AGENT_ID);
            String name = stringField(f, "name");
            String peer = stringField(f, "peer");
            Boolean starred = JsonBodyReader.optBooleanOr400(f, STARRED);
            Boolean side = JsonBodyReader.optBooleanOr400(f, "side");
            String q = stringField(f, "q");
            var tags = tagFilterField(f);
            if (tags == null) {
                ApiResponses.error(400, ApiResponses.INVALID_REQUEST, "filter.tag is a tag or an array of tags.");
                return;
            }
            List<Long> ftsIds = null;
            if (q != null) {
                ApiSearchController.refuseDeleteFromUnsureIndex(LuceneIndexer.Scope.CONVERSATION_MESSAGE);
                try {
                    ftsIds = searchConversationIds(q);
                } catch (IOException e) {
                    // Fail closed where the listing endpoint degrades open: treating
                    // an unreachable index as "no keyword constraint" would delete
                    // every row the other filters match, rather than the handful the
                    // operator counted before confirming.
                    ApiResponses.errorAndLog(e, 503, ApiResponses.SEARCH_FAILED,
                            "Search is unavailable, so the scope of this delete cannot be "
                                    + "resolved. Retry.");
                    return;
                }
                // The search itself can be what a full disk fails.
                ApiSearchController.refuseDeleteFromUnsureIndex(LuceneIndexer.Scope.CONVERSATION_MESSAGE);
            }
            int deleted = ConversationService.deleteByFilter(channel, agentId, name, peer,
                    starred, side, ConversationTags.Filter.of(tags), ftsIds);
            renderJSON(gson.toJson(new DeletedCountResponse(deleted)));
            return;
        }

        badRequest();
    }

    private static @Nullable String stringField(JsonObject obj, String key) {
        if (!obj.has(key) || obj.get(key).isJsonNull()) return null;
        var s = obj.get(key).getAsString();
        return (s == null || s.isBlank()) ? null : s;
    }

    /**
     * {@code filter.tag} for a delete: no tags when absent, one for a string, those of an array of strings, and null for
     * anything else, which the delete refuses rather than widen to every tag.
     */
    private static @Nullable List<String> tagFilterField(JsonObject filter) {
        var element = filter.get("tag");
        if (element == null || element.isJsonNull()) return List.of();
        if (element.isJsonPrimitive() && element.getAsJsonPrimitive().isString()) return List.of(element.getAsString());
        return stringArrayField(filter, "tag");
    }

    /** The array at {@code key} when every element is a JSON string; null when it is absent or anything else. */
    private static @Nullable List<String> stringArrayField(JsonObject obj, String key) {
        if (!obj.has(key) || !obj.get(key).isJsonArray()) return null;
        var out = new ArrayList<String>();
        for (var el : obj.getAsJsonArray(key)) {
            if (!el.isJsonPrimitive() || !el.getAsJsonPrimitive().isString()) return null;
            out.add(el.getAsString());
        }
        return out;
    }

    private static @Nullable Long longField(JsonObject obj, String key) {
        if (!obj.has(key) || obj.get(key).isJsonNull()) return null;
        return obj.get(key).getAsLong();
    }

    /**
     * GET /api/conversations/channels — Distinct channel types in use.
     */
    @ApiResponse(responseCode = "200", content = @Content(array = @ArraySchema(schema = @Schema(type = "string"))))
    @Operation(summary = "List the distinct channel types currently in use across conversations")
    @AgentAccess(value = OWN_ONLY,
            reason = "the distinct set is taken over the caller's own conversations (JCLAW-1270)")
    public static void listConversationChannels() {
        var scoped = RequestPrincipal.scopedAgentId(null);
        var jpql = "SELECT DISTINCT c.channelType FROM Conversation c"
                + (scoped == null ? "" : " WHERE c.agent.id = :agentId")
                + " ORDER BY c.channelType";
        var query = JPA.em().createQuery(jpql, String.class);
        if (scoped != null) query.setParameter(AGENT_ID, scoped);
        renderJSON(gson.toJson(query.getResultList()));
    }

    /**
     * PUT /api/conversations/{id}/model-override (JCLAW-108)
     *
     * <p>Write a conversation-scoped model override. Body:
     * {@code {"modelProvider": "openrouter", "modelId": "google-flash"}}.
     * Both fields must be present and non-blank. The provider/model pair is
     * validated against {@link llm.ProviderRegistry} before the write lands —
     * invalid combinations return 400 with an explanatory message.
     *
     * <p>Counterpart to the chat-page model dropdown's onModelChange (which
     * now writes a conversation override instead of mutating the Agent row)
     * and to the {@code /model NAME} slash command (which shares validation
     * logic via {@link slash.Commands#performModelSwitch}).
     */
    @SuppressWarnings("java:S2259")
    @RequestBody(required = true, content = @Content(schema = @Schema(implementation = ModelOverrideRequest.class)))
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = ModelOverrideResponse.class)))
    @Operation(summary = "Set a conversation-scoped model provider/model override, validated against the provider registry")
    @AgentAccess(value = OWN_ONLY,
            reason = "the operator and main only: a custom agent never changes the model or thinking level it runs on (JF-286)")
    public static void setModelOverride(Long id) {
        requireOperatorOrMainForModelChoice();
        Conversation conversation = requireConversation(id);

        var body = JsonBodyReader.readJsonBody();
        if (body == null || !body.has("modelProvider") || !body.has("modelId")) {
            badRequest();
            throw ApiResponses.unreachable();
        }
        var newProvider = body.get("modelProvider").getAsString();
        var newModelId = body.get("modelId").getAsString();
        if (newProvider == null || newProvider.isBlank()
                || newModelId == null || newModelId.isBlank()) badRequest();

        // Validate against ProviderRegistry — same checks as /model NAME. The router (JCLAW-1222)
        // is a catalog entry of its own, present while it has models to route to.
        if (!ModelRouter.PROVIDER.equals(newProvider) && ProviderRegistry.get(newProvider) == null) {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST,
                    "Provider '" + newProvider + "' is not configured.");
            return;
        }
        if (ModelRouter.findModel(newProvider, newModelId).isEmpty()) {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST,
                    "Provider '" + newProvider + "' has no model with id '" + newModelId + "'.");
            return;
        }

        var choiceBefore = ModelChoiceLog.of(conversation);
        ConversationService.setModelOverride(conversation, newProvider, newModelId);
        ModelChoiceLog.changed(conversation, choiceBefore);
        renderJSON(gson.toJson(new ModelOverrideResponse(newProvider, newModelId)));
    }

    /**
     * DELETE /api/conversations/{id}/model-override (JCLAW-108)
     *
     * <p>Clear the conversation-scoped override, reverting to the agent's
     * default. Idempotent — returns 200 whether or not an override was set.
     */
    @SuppressWarnings("java:S2259")
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = StatusResponse.class)))
    @Operation(summary = "Clear a conversation's model override, reverting to the agent default (idempotent)")
    @AgentAccess(value = OWN_ONLY,
            reason = "the operator and main only: a custom agent never changes the model or thinking level it runs on (JF-286)")
    public static void clearModelOverride(Long id) {
        requireOperatorOrMainForModelChoice();
        Conversation conversation = requireConversation(id);
        var choiceBefore = ModelChoiceLog.of(conversation);
        ConversationService.clearModelOverride(conversation);
        ModelChoiceLog.changed(conversation, choiceBefore);
        renderJSON(gson.toJson(new StatusResponse("cleared")));
    }

    /** Body of {@code PUT /api/conversations/{id}/thinking-override}. */
    public record ThinkingOverrideResponse(String thinkingMode) {}

    /**
     * PUT /api/conversations/{id}/thinking-override — set the conversation-scoped thinking
     * mode (JCLAW-1196): {@code "off"} or a level the effective model advertises. The agent's
     * default is untouched; DELETE clears it.
     */
    @SuppressWarnings("java:S2259")
    @AgentAccess(value = OWN_ONLY,
            reason = "the operator and main only: a custom agent never changes the model or thinking level it runs on (JF-286)")
    public static void setThinkingOverride(Long id) {
        requireOperatorOrMainForModelChoice();
        Conversation conversation = requireConversation(id);
        var body = JsonBodyReader.readJsonBody();
        if (body == null || !body.has(THINKING_MODE) || body.get(THINKING_MODE).isJsonNull()) {
            badRequest();
            throw ApiResponses.unreachable();
        }
        var mode = body.get(THINKING_MODE).getAsString();
        if (mode == null || mode.isBlank()) {
            badRequest();
            throw ApiResponses.unreachable();
        }
        var agent = conversation.agent;
        var rejection = ConversationService.thinkingOverrideRejection(
                ModelOverrideResolver.provider(conversation, agent),
                ModelOverrideResolver.modelId(conversation, agent), mode);
        if (rejection != null) {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST, rejection);
            return;
        }
        ConversationService.setThinkingOverride(conversation, mode);
        renderJSON(gson.toJson(new ThinkingOverrideResponse(mode)));
    }

    /** DELETE /api/conversations/{id}/thinking-override — back to the agent's default. */
    @AgentAccess(value = OWN_ONLY,
            reason = "the operator and main only: a custom agent never changes the model or thinking level it runs on (JF-286)")
    public static void clearThinkingOverride(Long id) {
        requireOperatorOrMainForModelChoice();
        Conversation conversation = requireConversation(id);
        ConversationService.setThinkingOverride(conversation, null);
        renderJSON(gson.toJson(new StatusResponse("cleared")));
    }

    /**
     * PUT /api/conversations/{id}/name
     *
     * <p>Body: {@code {"name": "Invoice thread"}}. A blank name or one over the column's
     * 100-character cap is a 400 rather than a truncation, so what is stored is never
     * quietly different from what the operator typed.
     */
    @SuppressWarnings("java:S2259")
    @RequestBody(required = true, content = @Content(schema = @Schema(implementation = RenameRequest.class)))
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = NameResponse.class)))
    @Operation(summary = "Rename a conversation; the name is non-blank and at most 100 characters")
    @AgentAccess(value = OWN_ONLY,
            reason = "conversation metadata; the destructive siblings in this controller are operator-only")
    public static void renameConversation(Long id) {
        Conversation conversation = requireConversation(id);

        var body = JsonBodyReader.readJsonBody();
        var name = body == null ? null : stringField(body, "name");
        if (name == null) {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST, "A non-blank 'name' is required.");
            return;
        }
        var trimmed = name.trim();
        if (trimmed.length() > MAX_NAME_LENGTH) {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST,
                    "Name must be at most " + MAX_NAME_LENGTH + " characters.");
            return;
        }

        ConversationService.rename(conversation, trimmed);
        renderJSON(gson.toJson(new NameResponse(trimmed)));
    }

    /**
     * PUT /api/conversations/{id}/star — mark the conversation a favorite.
     * Idempotent; the list's {@code starred=true} filter reads the same column.
     */
    @SuppressWarnings("java:S2259")
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = StatusResponse.class)))
    @Operation(summary = "Star a conversation (idempotent)")
    @AgentAccess(value = OWN_ONLY,
            reason = "operator-visible flag, reversible in one call")
    public static void starConversation(Long id) {
        ConversationService.setStarred(requireConversation(id), true);
        renderJSON(gson.toJson(new StatusResponse(STARRED)));
    }

    /** DELETE /api/conversations/{id}/star — clear the favorite marker. Idempotent. */
    @SuppressWarnings("java:S2259")
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = StatusResponse.class)))
    @Operation(summary = "Unstar a conversation (idempotent)")
    @AgentAccess(value = OWN_ONLY,
            reason = "operator-visible flag, reversible in one call")
    public static void unstarConversation(Long id) {
        ConversationService.setStarred(requireConversation(id), false);
        renderJSON(gson.toJson(new StatusResponse("unstarred")));
    }

    /**
     * PUT /api/conversations/{id}/pin — move the conversation into the pinned
     * section above the list. Idempotent, but 409s once
     * {@link ConversationService#MAX_PINNED} are already pinned: the alternative
     * (evicting the oldest pin) would silently undo an operator's choice.
     */
    @SuppressWarnings("java:S2259")
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = StatusResponse.class)))
    @ApiResponse(responseCode = "409", description = "The pinned-conversation cap is already reached")
    @Operation(summary = "Pin a conversation, up to a cap of 10 (idempotent below the cap)")
    @AgentAccess(value = OWN_ONLY,
            reason = "pinning is capped at ten and reversible")
    public static void pinConversation(Long id) {
        if (!ConversationService.pin(requireConversation(id))) {
            ApiResponses.error(409, ApiResponses.CONFLICT,
                    "At most " + ConversationService.MAX_PINNED
                            + " conversations can be pinned. Unpin one first.");
            return;
        }
        renderJSON(gson.toJson(new StatusResponse(PINNED)));
    }

    /** DELETE /api/conversations/{id}/pin — return the conversation to the list. Idempotent. */
    @SuppressWarnings("java:S2259")
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = StatusResponse.class)))
    @Operation(summary = "Unpin a conversation (idempotent)")
    @AgentAccess(value = OWN_ONLY,
            reason = "reversible in one call")
    public static void unpinConversation(Long id) {
        ConversationService.unpin(requireConversation(id));
        renderJSON(gson.toJson(new StatusResponse("unpinned")));
    }

    /** GET /api/conversations/tags — the tags on the conversations the caller reaches, the page's suggestions. */
    @ApiResponse(responseCode = "200", content = @Content(array = @ArraySchema(schema = @Schema(implementation = ConversationTags.TagCount.class))))
    @Operation(summary = "List the tags in use on conversations, each with how many carry it, most used first")
    @AgentAccess(value = OWN_ONLY,
            reason = "counted over the calling agent's conversations only; main counts every agent's")
    public static void listConversationTags() {
        renderJSON(gson.toJson(ConversationTags.inUse(RequestPrincipal.scopedAgentId(null))));
    }

    /**
     * PUT /api/conversations/{id}/tags — replace the conversation's tags with the body's {@code tags}. Each is trimmed,
     * lowercased and its whitespace collapsed; one that is then empty, over 40 characters or holds a comma, or a set
     * over 20, is a 400 naming the rule and stores nothing. A client editing one tag at a time adds and removes
     * instead: a replace built from tags it read earlier deletes any an agent added since.
     */
    @RequestBody(required = true, content = @Content(schema = @Schema(implementation = TagsRequest.class)))
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = TagsResponse.class)))
    @Operation(summary = "Replace a conversation's tags; answers them normalized and sorted")
    @AgentAccess(value = OPERATOR_ONLY,
            reason = "an agent sending the tags it means to set would delete the operator's; it adds and removes")
    public static void setConversationTags(Long id) {
        editTags(id, ConversationTags::replace);
    }

    /**
     * POST /api/conversations/{id}/tags — add the body's {@code tags} to the conversation's, leaving the rest; one it
     * already carries is a no-op. The rules and the 400s are the replace's, the cap counted on the result.
     */
    @RequestBody(required = true, content = @Content(schema = @Schema(implementation = TagsRequest.class)))
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = TagsResponse.class)))
    @Operation(summary = "Add tags to a conversation, keeping the others; answers them all normalized and sorted")
    @AgentAccess(value = OWN_ONLY,
            reason = "conversation metadata, reversible in one call, like rename, star and pin")
    public static void addConversationTags(Long id) {
        editTags(id, ConversationTags::add);
    }

    /**
     * DELETE /api/conversations/{id}/tags — take the body's {@code tags} off the conversation, leaving the rest; one
     * it does not carry is a no-op, so a tag no rule would store is one too.
     */
    @RequestBody(required = true, content = @Content(schema = @Schema(implementation = TagsRequest.class)))
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = TagsResponse.class)))
    @Operation(summary = "Remove tags from a conversation, keeping the others; answers the rest normalized and sorted")
    @AgentAccess(value = OWN_ONLY,
            reason = "conversation metadata, reversible in one call, like rename, star and pin")
    public static void removeConversationTags(Long id) {
        editTags(id, ConversationTags::remove);
    }

    @SuppressWarnings("java:S2259")
    private static void editTags(Long id, BiFunction<Conversation, Collection<String>, List<String>> edit) {
        Conversation conversation = requireConversation(id);
        var body = JsonBodyReader.readJsonBody();
        var raw = body == null ? null : stringArrayField(body, "tags");
        if (raw == null) {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST, "A 'tags' array of strings is required.");
            return;
        }
        List<String> stored;
        try {
            stored = edit.apply(conversation, raw);
        } catch (ConversationTags.TagRuleException e) {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST, e.rule());
            return;
        }
        renderJSON(gson.toJson(new TagsResponse(stored)));
    }

    /**
     * PUT /api/conversations/{id}/links/{otherId} — link two conversations, two ways. Linking a pair already linked,
     * or a side conversation to the one it started from, is a no-op; a conversation linking to itself is a 400.
     */
    @SuppressWarnings("java:S2259")
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = LinksResponse.class)))
    @Operation(summary = "Link two conversations (two-way, idempotent); answers the first one's links")
    @AgentAccess(value = OWN_ONLY,
            reason = "both conversations must be the calling agent's; reversible in one call")
    public static void linkConversation(Long id, Long otherId) {
        Conversation conversation = requireConversation(id);
        Conversation other = requireConversation(otherId);
        try {
            ConversationLinks.link(conversation, other);
        } catch (ConversationLinks.LinkRuleException e) {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST, e.rule());
            return;
        }
        renderJSON(gson.toJson(new LinksResponse(ConversationLinks.linksOf(conversation, callerReach()))));
    }

    /**
     * DELETE /api/conversations/{id}/links/{otherId} — remove the link between two conversations; a pair not linked is
     * a no-op. A side conversation's link to the one it started from is not removable: a 400.
     */
    @SuppressWarnings("java:S2259")
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = LinksResponse.class)))
    @Operation(summary = "Unlink two conversations (idempotent); answers the first one's links")
    @AgentAccess(value = OWN_ONLY,
            reason = "both conversations must be the calling agent's; reversible in one call")
    public static void unlinkConversation(Long id, Long otherId) {
        Conversation conversation = requireConversation(id);
        Conversation other = requireConversation(otherId);
        try {
            ConversationLinks.unlink(conversation, other);
        } catch (ConversationLinks.LinkRuleException e) {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST, e.rule());
            return;
        }
        renderJSON(gson.toJson(new LinksResponse(ConversationLinks.linksOf(conversation, callerReach()))));
    }

    // --- Helpers ---

    /** JF-286: the model and thinking level an agent runs on are main's and the operator's to choose. */
    private static void requireOperatorOrMainForModelChoice() {
        if (!RequestPrincipal.isOperatorOrMainAgent()) {
            ApiResponses.error(403, ApiResponses.AGENT_SCOPE,
                    "Only the operator or the main agent may change a conversation's model or thinking level.");
        }
    }

    /**
     * Load the addressed conversation or end the request — 404 when it does not exist, 403 when
     * it belongs to another agent (JCLAW-1270).
     *
     * <p>Every {@code /api/conversations/{id}} action routes through here, so the ownership check
     * lives in one place; {@code Conversation.agent} is non-null, so no unowned row falls through.
     * {@code main} reaches every agent's conversations; nothing reaches up or across.
     */
    private static Conversation requireConversation(Long id) {
        Conversation conversation = ConversationService.findById(id);
        if (conversation == null) {
            notFound();
            throw ApiResponses.unreachable();
        }
        if (!RequestPrincipal.mayReachAgentScopedRow(conversation.agent)) {
            ApiResponses.error(403, ApiResponses.AGENT_SCOPE,
                    "Conversation " + id + " belongs to another agent.");
        }
        return conversation;
    }

    private static void setPaginationHeaders(long total) {
        response.setHeader("X-Total-Count", String.valueOf(total));
        response.setHeader("Access-Control-Expose-Headers", "X-Total-Count");
    }

    /**
     * Map the DataTable sort column + direction to an ORDER BY. Columns are a
     * closed whitelist keyed by the frontend column ids; direction resolves to
     * the ASC/DESC literal, so the concatenated JPQL carries no user input. An
     * absent/unknown column falls back to the recency default (newest first).
     * A stable id tiebreak keeps paging deterministic across equal sort keys.
     */
    private static String orderByClause(String sort, String dir) {
        String col = switch (sort == null ? "" : sort) {
            case "preview" -> "c.preview";
            case CHANNEL_TYPE -> "c.channelType";
            case "agentName" -> "c.agent.name";
            case "peerId" -> "c.peerId";
            case "messageCount" -> "c.messageCount";
            case CREATED_AT -> "c.createdAt";
            case "updatedAt" -> "c.updatedAt";
            default -> null;
        };
        if (col == null) return "ORDER BY c.updatedAt DESC";
        String direction = "desc".equalsIgnoreCase(dir) ? "DESC" : "ASC";
        return "ORDER BY " + col + " " + direction + ", c.id ASC";
    }

    /**
     * JCLAW-171: shared row→map serialization used by both the list endpoint
     * and the new single-conversation endpoint, so the wire shape stays
     * identical between them. Adding a field here surfaces it in both
     * places automatically — the alternative (two parallel inline blocks)
     * was the kind of subtle drift this codebase has accumulated bug fixes
     * for elsewhere.
     */
    private static Map<String, Object> conversationToMap(Conversation c, long compactionCount, long messageRowCount,
                                                         long userPromptCount,
                                                         SideConversations.@Nullable Parent sideOf, List<String> tags,
                                                         long linkCount, int backgroundGoing,
                                                         WaitingQuestions.@Nullable Waiting waiting) {
        var map = new HashMap<String, Object>();
        map.put("id", c.id);
        map.put(AGENT_ID, c.agent.id);
        map.put("agentName", c.agent.name);
        map.put(CHANNEL_TYPE, c.channelType);
        map.put("peerId", c.peerId);
        map.put(CREATED_AT, c.createdAt.toString());
        map.put("updatedAt", c.updatedAt.toString());
        map.put("messageCount", c.messageCount);
        map.put("preview", c.preview != null ? c.preview : "");
        map.put(STARRED, c.starred);
        map.put(PINNED, c.pinned);
        // JCLAW-108: expose override fields so the chat UI's model
        // dropdown can reflect the effective model for the open
        // conversation, and so the cost aggregator's per-turn attribution
        // knows whether subsequent turns inherit from the agent or from
        // a persisted override.
        map.put("modelProviderOverride", c.modelProviderOverride);
        map.put("modelIdOverride", c.modelIdOverride);
        map.put("thinkingModeOverride", c.thinkingModeOverride);
        // JCLAW-267: surface the parent-conversation FK so the sidebar can
        // render a "child of parent X" badge for session-mode subagent
        // conversations (they live as their own rows alongside top-level
        // chats; the badge tells the operator at a glance which ones are
        // delegated runs vs. user-initiated). Null for top-level convos.
        if (c.parentConversation != null) {
            map.put("parentConversationId", c.parentConversation.id);
        }
        // JCLAW: count of SessionCompaction rows for this conversation,
        // surfaced to the chat-header context meter so the operator can
        // see at a glance whether the displayed "current context" reading
        // is a fresh prompt or has been reset by compaction (and how many
        // times). Cheap COUNT on an indexed column; no need to denormalize.
        map.put("compactionCount", compactionCount);
        // The chat-header meter's All saved messages, counted from the rows; messageCount stores the same
        // number for the list to sort on. A prompt is one USER row.
        map.put("messageRowCount", messageRowCount);
        map.put("userPromptCount", userPromptCount);
        var checklist = CheckListTool.storedItems(c.checklist);
        if (checklist != null) map.put("checklist", checklist);
        if (sideOf != null) {
            map.put("sideOf", sideOf);
            map.put("sideInheritedThrough", c.sideInheritedThrough);
        }
        map.put("tags", tags);
        map.put("linkCount", linkCount);
        map.put("running", ConversationQueue.isBusy(c.id));
        var runningSince = ConversationQueue.runningSince(c.id);
        if (runningSince != null) map.put("runningSince", runningSince.toString());
        map.put("backgroundGoing", backgroundGoing);
        if (waiting != null) {
            map.put("questionsWaiting", waiting.count());
            map.put("waitingUntil", waiting.until().toString());
        }
        return map;
    }

    /**
     * JCLAW-170: stamp the current registry's {@link agents.ToolRegistry#iconFor}
     * hint onto each persisted tool-call entry on the way out of /messages, and
     * normalize the shape to a JSON array.
     *
     * <p>The persisted column holds a single ToolCall object per assistant row
     * ({@code gson.toJson(tc)} in {@code ParallelToolExecutor.commitOneResult})
     * rather than a proper array — each tool invocation gets its own row so
     * the persisted shape is {@code {id, type, function: {name, arguments}}}
     * for one call or, in theory, an array for callers that batch. This
     * helper accepts either shape, adds an {@code icon} sibling to each
     * call object, and always returns an array so the frontend's hydrator
     * can iterate uniformly. Returns {@code null} on null/blank input or
     * malformed JSON so the UI's guard on missing tool-call columns still
     * works.
     */
    private static @Nullable JsonArray enrichToolCallsWithIcons(String toolCallsJson) {
        if (toolCallsJson == null || toolCallsJson.isBlank()) return null;
        try {
            var parsed = JsonParser.parseString(toolCallsJson);
            JsonArray arr;
            if (parsed.isJsonArray()) {
                arr = parsed.getAsJsonArray();
            }
            else if (parsed.isJsonObject()) {
                arr = new JsonArray();
                arr.add(parsed.getAsJsonObject());
            }
            else {
                return null;
            }
            for (var el : arr) {
                if (!el.isJsonObject()) continue;
                var obj = el.getAsJsonObject();
                String name = null;
                if (obj.has(KEY_FUNCTION) && obj.get(KEY_FUNCTION).isJsonObject()) {
                    var fn = obj.getAsJsonObject(KEY_FUNCTION);
                    if (fn.has("name")) name = fn.get("name").getAsString();
                }
                obj.addProperty("icon", ToolRegistry.iconFor(name));
            }
            return arr;
        } catch (Exception _) {
            // Malformed persisted JSON — drop to null rather than crash the /messages endpoint.
            return null;
        }
    }
}
