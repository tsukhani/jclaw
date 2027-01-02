package controllers;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.ArraySchema;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.parameters.RequestBody;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import models.EventLog;
import models.Message;
import models.SubagentRun;
import org.jspecify.annotations.Nullable;
import play.db.jpa.JPA;
import play.mvc.Controller;
import play.mvc.With;
import services.EventLogger;
import services.SubagentRegistry;
import services.search.LuceneIndexer;
import services.search.MessageSearch;
import tools.SubagentSpawnTool;
import utils.ApiResponses;
import utils.JpqlFilter;
import utils.JsonArgs;
import utils.Strings;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Gatherers;
import java.util.stream.IntStream;

import static controllers.AgentAccess.Level.OWN_ONLY;
import static utils.GsonHolder.GSON;

/**
 * JCLAW-271: REST surface for the SubagentRuns admin page. Lists
 * {@link SubagentRun} rows with optional filters (parent_agent_id, status,
 * since) and offers a single-purpose kill endpoint that delegates to the
 * shared {@link SubagentRegistry} kill primitive — same code path as the
 * {@code /subagent kill} slash command, so an operator gets identical
 * semantics regardless of where they invoke from.
 *
 * <p>Mode is read from the most recent {@code SUBAGENT_SPAWN} EventLog row
 * for each run id, since {@link SubagentRun} doesn't carry mode as a column
 * (the typed {@link services.EventLogger#recordSubagentSpawn} helper stashes
 * it in the JSON details payload). Best-effort: when no event row exists
 * (test fixtures that bypass the spawn tool, JVM restart that pre-dated
 * JCLAW-272's emission), mode is rendered as null.
 */
@With(AuthCheck.class)
public class ApiSubagentRunsController extends Controller {

    private static final String MISSING_RUN_ID = "Missing run id.";
    private static final Gson gson = GSON;

    private static final String KEY_REASON = "reason";
    private static final String KEY_RUN_ID = "run_id";
    private static final String HDR_TOTAL_COUNT = "X-Total-Count";
    /** The parts of the search index {@link #ftsSubagentRunIds} reads. */
    private static final LuceneIndexer.Scope[] SEARCHED =
            {LuceneIndexer.Scope.SUBAGENT_RUN, LuceneIndexer.Scope.CONVERSATION_MESSAGE};

    // Run "status" reused as a filter path, request-body field, and sort-whitelist key.
    private static final String STATUS = "status";
    private static final String COL_STARTED_AT = "r.startedAt";
    // The workdir arm covers rows written before the runtime column; a run that failed before it got a folder has only the first.
    private static final String CODING_RUN =
            "(r.runtime = '" + SubagentSpawnTool.RUNTIME_ACP + "' OR r.workdir IS NOT NULL)";
    // LEFT on the two parents: a run has one or the other, and an inner join would drop the row.
    private static final String RUN_FETCH = "JOIN FETCH r.parentAgent JOIN FETCH r.childAgent "
            + "LEFT JOIN FETCH r.parentConversation JOIN FETCH r.childConversation "
            + "LEFT JOIN FETCH r.parentTaskRun tr LEFT JOIN FETCH tr.task";

    /**
     * Longest outcome a list row carries before {@link Strings#truncate} cuts it. With every other field at its
     * longest a row runs to about 1,600 characters, so a page of {@link #LIST_DEFAULT_LIMIT} comes to about 44,000,
     * under {@link tools.JClawApiTool#MAX_RESPONSE_CHARS}; on 2026-10-27 full outcomes made a page of 100 1.10 MB.
     */
    public static final int OUTCOME_EXCERPT_CHARS = 200;
    public static final int LIST_DEFAULT_LIMIT = 25;

    /**
     * One run. In a list row {@code outcome} is cut to {@link #OUTCOME_EXCERPT_CHARS} and {@code outcomeTruncated}
     * says whether it was; {@link #get} returns it whole.
     */
    // S107: each component is one field of a run's JSON view; nesting them would change the wire shape.
    @SuppressWarnings("java:S107")
    public record SubagentRunView(Long id, @Nullable Long parentAgentId, @Nullable String parentAgentName,
                                  @Nullable Long childAgentId, @Nullable String childAgentName,
                                  @Nullable Long parentConversationId, @Nullable Long parentTaskRunId,
                                  @Nullable Long parentTaskId, @Nullable String parentTaskName,
                                  @Nullable Long childConversationId,
                                  @Nullable String label, @Nullable String mode, @Nullable String status, @Nullable String startedAt,
                                  @Nullable String endedAt, @Nullable String outcome, boolean outcomeTruncated,
                                  String workdir) {}

    public record KillRequest(String reason) {}

    public record KillResponse(boolean killed, @Nullable String status, String message) {}

    /** JCLAW-662: one persisted coding-harness step in the replay transcript. */
    public record StepView(int seq, @Nullable String kind, String text, @Nullable String createdAt) {}

    /**
     * GET /api/subagent-runs — list runs with optional filters.
     *
     * <p>Filter shape mirrors {@link ApiLogsController#list} for consistency:
     * each param is independently optional, AND-ed together at the DB layer
     * via {@link JpqlFilter}. {@code since} is parsed as ISO-8601; a
     * malformed value returns 400 rather than silently dropping the filter
     * (operators would otherwise see a broader result set than they asked
     * for and assume the filter applied).
     *
     * <p>Pagination: capped at 500, defaults to {@link #LIST_DEFAULT_LIMIT},
     * surfaced as {@code X-Total-Count} header for client-side range display.
     */
    @ApiResponse(responseCode = "200", content = @Content(array = @ArraySchema(schema = @Schema(implementation = SubagentRunView.class))))
    @Operation(summary = "List subagent runs with optional filters and pagination; each outcome is an excerpt, "
            + "and a run's whole outcome comes from GET /api/subagent-runs/{id}")
    @AgentAccess(value = OWN_ONLY,
            reason = "the parent-agent filter is pinned to the caller before the query runs; main reaches every agent's")
    public static void list(Long parentAgentId, Long parentConversationId, Long parentTaskRunId, Boolean coding,
                            String status, String since, String q,
                            String sort, String dir,
                            Integer limit, Integer offset) {
        Instant sinceInstant = parseSinceFilter(since);
        SubagentRun.Status statusEnum = parseStatusFilter(status);
        // JCLAW-806: qualify every filter path with the root alias `r.`. The
        // JOIN FETCH below pulls the four associated entities into query scope,
        // so an unqualified attribute (e.g. `status`, `parentAgent.id`) is now
        // ambiguous under Hibernate 7 strict HQL. `r.` is valid for both the
        // fetch query and the fetch-less COUNT.
        var filter = new JpqlFilter()
                .eq("r.parentAgent.id", scopedParentAgentId(parentAgentId))
                .eq("r.parentConversation.id", parentConversationId)
                .eq("r.parentTaskRun.id", parentTaskRunId)
                .eq("r." + STATUS, statusEnum)
                .gte(COL_STARTED_AT, sinceInstant);

        // JCLAW-304: q narrows by run id — see ftsSubagentRunIds for the two-scope
        // union and the null / empty / non-empty tri-state.
        if (q != null && !q.isBlank()) ApiSearchController.noteShortIndex(SEARCHED);
        var ftsRunIds = ftsSubagentRunIds(q);

        var where = filter.toWhereClause();
        if (Boolean.TRUE.equals(coding)) {
            where = where.isEmpty() ? CODING_RUN : where + " AND " + CODING_RUN;
        }
        if (ftsRunIds != null) {
            if (ftsRunIds.isEmpty()) {
                response.setHeader(HDR_TOTAL_COUNT, "0");
                response.setHeader("Access-Control-Expose-Headers", HDR_TOTAL_COUNT);
                renderJSON("[]");
            }
            where = where.isEmpty() ? "r.id IN (:fts)" : where + " AND r.id IN (:fts)";
        }

        int effectiveLimit = (limit != null && limit > 0) ? Math.min(limit, PagedJpqlQuery.MAX_LIMIT) : LIST_DEFAULT_LIMIT;
        int effectiveOffset = (offset != null && offset >= 0) ? offset : 0;

        // JCLAW-722: WHERE -> bind -> COUNT -> paginate assembled once. The named
        // :fts id-set (JCLAW-304) binds alongside JpqlFilter's positional ?1..?N
        // values through the same single binding path, so the COUNT and the SELECT
        // can never diverge.
        var page = PagedJpqlQuery.of(SubagentRun.class, "SubagentRun r", "r")
                // JCLAW-806: eagerly join the to-one FKs that toView dereferences per
                // row (parent/child agent + conversation, and the starting task run).
                // Without this each row fires ~4 EAGER SELECTs (~2000 on a 500-row
                // page). All are to-ONE, so the fetch join is pagination-safe
                // (no in-memory pagination); the COUNT drops it (see PagedJpqlQuery).
                // Mirrors ApiConversationsController.listConversations' JOIN FETCH c.agent.
                .joinFetch(RUN_FETCH)
                .where(where)
                .positionalParams(filter.paramList())
                .namedParam("fts", ftsRunIds)
                .orderBy(orderByClause(sort, dir))
                .page(effectiveOffset, effectiveLimit)
                .execute();
        List<SubagentRun> runs = page.rows();

        response.setHeader(HDR_TOTAL_COUNT, String.valueOf(page.total()));
        response.setHeader("Access-Control-Expose-Headers", HDR_TOTAL_COUNT);

        // Bulk-lookup modes from the SUBAGENT_SPAWN events so we don't issue
        // one query per row. Cheap because the events table is indexed on
        // category, and the result-set size is bounded by `effectiveLimit`.
        Map<Long, String> modeByRunId = collectModesForRuns(runs);

        var result = runs.stream().map(r -> toView(r, modeByRunId, false)).toList();
        renderJSON(gson.toJson(result));
    }

    /** GET /api/subagent-runs/{id} — one run with its whole outcome, which a list row carries only an excerpt of. */
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = SubagentRunView.class)))
    @Operation(summary = "Get one subagent run with its whole outcome")
    @AgentAccess(value = OWN_ONLY,
            reason = "a run's outcome is read only by the agent that started it; main reaches every agent's")
    public static void get(Long id) {
        if (id == null) {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST, MISSING_RUN_ID);
            return;
        }
        var run = SubagentRegistry.findRunById(id);
        if (run == null) {
            ApiResponses.error(404, ApiResponses.NOT_FOUND, "Run " + id + " not found.");
            return;
        }
        requireOwnRun(run);
        renderJSON(gson.toJson(toView(run, collectModesForRuns(List.of(run)), true)));
    }

    /**
     * JCLAW-304: union of (a) direct SUBAGENT_RUN scope hits on the
     * label + outcome virtual document and (b) runs whose child
     * conversation transcript matches via the CONVERSATION_MESSAGE
     * scope. Returns null when q is null/blank (caller treats null as
     * "no FTS filter"). Returns an empty list when the union was empty
     * (caller short-circuits). Returns the union otherwise.
     *
     * <p>This double-scope union is the operationally useful shape
     * because subagent runs are the one entity that carries BOTH its
     * own narrative content AND a full transcript via the child
     * conversation. Operators rarely remember the run label; they
     * remember what went wrong inside the run.
     */
    @SuppressWarnings("java:S1168") // null vs empty-list is a deliberate tri-state: null = "no q filter, return all rows"; empty = "matched nothing, render zero rows"; non-empty = "narrow" (see callers in list())
    private static @Nullable List<Long> ftsSubagentRunIds(@Nullable String q) {
        if (q == null || q.isBlank()) return null;
        try {
            return runIdsByText(q);
        } catch (IOException e) {
            EventLogger.warn("search", null, null,
                    "FTS lookup failed for subagent runs q='%s': %s"
                            .formatted(q, e.getMessage()));
            return null;
        }
    }

    private static List<Long> runIdsByText(String q) throws IOException {
        var directIds = MessageSearch.searchIds(
                LuceneIndexer.Scope.SUBAGENT_RUN, q, 500);
        var messageIds = MessageSearch.searchIds(
                LuceneIndexer.Scope.CONVERSATION_MESSAGE, q, 500);

        Set<Long> union = new HashSet<>(directIds);
        if (!messageIds.isEmpty()) {
            @SuppressWarnings("unchecked")
            var transcriptRunIds = (List<Long>) JPA.em()
                    .createQuery("SELECT r.id FROM SubagentRun r WHERE r.childConversation.id IN "
                            + "(SELECT m.conversation.id FROM Message m WHERE m.id IN :ids)")
                    .setParameter("ids", messageIds)
                    .getResultList();
            union.addAll(transcriptRunIds);
        }
        return union.isEmpty() ? List.of() : List.copyOf(union);
    }

    private static @Nullable Instant parseSinceFilter(@Nullable String since) {
        if (since == null || since.isBlank()) return null;
        try {
            return Instant.parse(since);
        } catch (Exception _) {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST,
                    "Invalid 'since' value '" + since + "' — expected ISO-8601 instant.");
            throw ApiResponses.unreachable();
        }
    }

    private static SubagentRun.@Nullable Status parseStatusFilter(@Nullable String status) {
        if (status == null || status.isBlank()) return null;
        try {
            return SubagentRun.Status.valueOf(status.toUpperCase());
        } catch (IllegalArgumentException _) {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST,
                    "Invalid 'status' value '" + status
                            + "' — expected one of RUNNING / COMPLETED / FAILED / KILLED / TIMEOUT.");
            throw ApiResponses.unreachable();
        }
    }

    private static SubagentRunView toView(SubagentRun r, Map<Long, String> modeByRunId, boolean wholeOutcome) {
        boolean cut = !wholeOutcome && r.outcome != null && r.outcome.length() > OUTCOME_EXCERPT_CHARS;
        return new SubagentRunView(
                r.id,
                r.parentAgent != null ? r.parentAgent.id : null,
                r.parentAgent != null ? r.parentAgent.name : null,
                r.childAgent != null ? r.childAgent.id : null,
                r.childAgent != null ? r.childAgent.name : null,
                r.parentConversation != null ? r.parentConversation.id : null,
                r.parentTaskRun != null ? r.parentTaskRun.id : null,
                r.parentTaskRun != null && r.parentTaskRun.task != null ? r.parentTaskRun.task.id : null,
                r.parentTaskRun != null && r.parentTaskRun.task != null ? r.parentTaskRun.task.name : null,
                r.childConversation != null ? r.childConversation.id : null,
                r.label,
                modeByRunId.get(r.id),
                r.status != null ? r.status.name() : null,
                r.startedAt != null ? r.startedAt.toString() : null,
                r.endedAt != null ? r.endedAt.toString() : null,
                cut ? Strings.truncate(r.outcome, OUTCOME_EXCERPT_CHARS) : r.outcome,
                cut,
                r.workdir
        );
    }

    /**
     * DELETE /api/subagent-runs/{id} — remove a subagent run with its transcript
     * and the child agent its spawn created; see {@link SubagentRegistry#deleteRun}
     * for what a run that reused an agent, or ran inline, leaves in place.
     *
     * <p>Restricted to terminal runs so an active stream isn't left
     * pointing at a deleted row. Operators wanting to drop a RUNNING
     * row should kill it first via {@link #kill(Long)} and then delete.
     */
    @ApiResponse(responseCode = "200")
    @Operation(summary = "Delete a terminal subagent run with its transcript and the agent it spawned")
    @AgentAccess(value = OWN_ONLY,
            reason = "an agent may erase runs it started; main reaches every agent's (JCLAW-1270)")
    public static void delete(Long id) {
        if (id == null) {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST, MISSING_RUN_ID);
            return;
        }
        var run = SubagentRegistry.findRunById(id);
        if (run == null) {
            ApiResponses.error(404, ApiResponses.NOT_FOUND, "Run " + id + " not found.");
            return;
        }
        requireOwnRun(run);
        // Reject mid-flight rows — the stream owner still holds a reference
        // and would NPE on the next persist. Kill-then-delete is the
        // two-step path for live runs.
        if (run.status == SubagentRun.Status.RUNNING) {
            ApiResponses.error(409, ApiResponses.CONFLICT,
                    "Run " + id + " is still RUNNING. Kill it first, then delete.");
            return;
        }
        SubagentRegistry.deleteRun(run.id);
        ApiResponses.ok("id", id);
    }

    /** Count of runs removed by a bulk delete. */
    public record DeletedCountResponse(int deleted) {}

    /**
     * DELETE /api/subagent-runs — bulk delete terminal runs, either by an
     * explicit {@code ids} array or by the same {@code filter} the list view
     * uses ("delete all matching"). Mirrors
     * {@link ApiConversationsController#deleteConversations}.
     *
     * <p>RUNNING rows are skipped, never rejected: a "delete all" over a mixed
     * set silently leaves live runs intact (kill-then-delete remains the path
     * for those, exactly as {@link #delete(Long)} enforces per-row). Each
     * removed run goes through {@link SubagentRegistry#deleteRun}.
     */
    @RequestBody(content = @Content(schema = @Schema(implementation = DeleteBulkRequest.class)))
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = DeletedCountResponse.class)))
    @Operation(summary = "Bulk delete terminal subagent runs by ids or filter (RUNNING rows are skipped)")
    @AgentAccess(value = OWN_ONLY,
            reason = "the filter is narrowed to the caller's own runs before it is applied (JCLAW-1270)")
    public static void deleteBulk() {
        var body = JsonBodyReader.readJsonBody();
        if (body == null) {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST, "Missing request body.");
            return;
        }

        int deleted;
        if (body.has("ids")) {
            deleted = deleteTerminalRuns(targetsFromIds(body).stream()
                    .filter(r -> RequestPrincipal.mayReachAgentScopedRow(r.parentAgent))
                    .toList());
        } else if (body.has("filter")) {
            var f = body.getAsJsonObject("filter");
            String statusRaw = stringField(f, STATUS);
            SubagentRun.Status statusEnum = parseStatusFilter(statusRaw);
            String sinceRaw = stringField(f, "since");
            Instant sinceInstant = parseSinceFilter(sinceRaw);
            String q = stringField(f, "q");
            List<Long> ftsRunIds = null;
            if (q != null && !q.isBlank()) {
                ApiSearchController.refuseDeleteFromUnsureIndex(SEARCHED);
                try {
                    ftsRunIds = runIdsByText(q);
                } catch (IOException e) {
                    // The list drops a text filter it cannot resolve. A delete that did would take every other run.
                    ApiResponses.errorAndLog(e, 503, ApiResponses.SEARCH_FAILED,
                            "Search is unavailable, so the scope of this delete cannot be resolved. Retry.");
                    return;
                }
                // The search itself can be what the full disk fails.
                ApiSearchController.refuseDeleteFromUnsureIndex(SEARCHED);
            }
            var matchingIds = findMatchingRunIds(
                    scopedParentAgentId(longField(f, "parentAgentId")),
                    longField(f, "parentConversationId"),
                    statusEnum, sinceInstant, ftsRunIds);
            deleted = deleteRunsByIdChunked(matchingIds);
        } else {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST, "Provide 'ids' or 'filter'.");
            return;
        }

        renderJSON(gson.toJson(new DeletedCountResponse(deleted)));
    }

    /** Refuse a run the caller's agent does not own. {@code main} owns every agent's. */
    private static void requireOwnRun(SubagentRun run) {
        if (!RequestPrincipal.mayReachAgentScopedRow(run.parentAgent)) {
            ApiResponses.error(403, ApiResponses.AGENT_SCOPE,
                    "Run " + run.id + " was started by another agent.");
        }
    }

    /**
     * Narrow a bulk filter to the caller before it runs, rather than refusing a filter that
     * names someone else: a delete-by-filter that quietly matched another agent's runs is the
     * failure mode, and pinning the column is what makes the query incapable of it. The operator
     * and {@code main} keep whatever they asked for, including no filter at all.
     */
    private static @Nullable Long scopedParentAgentId(@Nullable Long requested) {
        var caller = RequestPrincipal.callingAgent();
        if (!RequestPrincipal.isAgentOriginated()) return requested;
        if (caller == null) {
            ApiResponses.error(403, ApiResponses.AGENT_SCOPE,
                    "This request is agent-originated but names no agent, so its runs cannot be scoped.");
            throw ApiResponses.unreachable();
        }
        return caller.isMain() ? requested : caller.id;
    }

    /**
     * Resolve the explicit-ids delete set. An empty {@code ids} array yields an
     * empty list, so {@link #deleteBulk()} reports 0 deleted without special-casing.
     */
    private static List<SubagentRun> targetsFromIds(JsonObject body) {
        var ids = body.getAsJsonArray("ids").asList().stream().map(JsonElement::getAsLong).toList();
        if (ids.isEmpty()) return List.of();
        return JPA.em()
                .createQuery("SELECT r FROM SubagentRun r WHERE r.id IN :ids", SubagentRun.class)
                .setParameter("ids", ids)
                .getResultList();
    }

    /**
     * Cascade-delete every terminal run in {@code targets}, returning the count
     * actually removed. RUNNING rows are skipped (kill-first), never rejected —
     * each removed run goes through {@link SubagentRegistry#deleteRun}.
     */
    private static int deleteTerminalRuns(List<SubagentRun> targets) {
        int deleted = 0;
        for (var run : targets) {
            if (run.status == SubagentRun.Status.RUNNING) continue; // live rows: kill first
            SubagentRegistry.deleteRun(run.id);
            deleted++;
        }
        return deleted;
    }

    /** Shape of the {@link #deleteBulk()} request body (ids OR filter). */
    public record DeleteBulkRequest(List<Long> ids, DeleteFilter filter) {
        public record DeleteFilter(Long parentAgentId, Long parentConversationId,
                                   String status, String since, String q) {}
    }

    /**
     * Resolve the ids of every run matching the list-view filter, unpaginated,
     * for bulk delete. Mirrors the WHERE-clause + FTS construction in
     * {@link #list} so "delete all matching" targets exactly the rows the
     * operator sees. Projects {@code r.id} only — the row entities are hydrated
     * a bounded chunk at a time in {@link #deleteRunsByIdChunked}, so a
     * "delete all" over a large match set never loads the whole result into
     * memory. The {@code r.} qualification matches {@link #list}'s JCLAW-806
     * aliasing.
     */
    private static List<Long> findMatchingRunIds(@Nullable Long parentAgentId, @Nullable Long parentConversationId,
                                                 SubagentRun.@Nullable Status status, @Nullable Instant since,
                                                 @Nullable List<Long> ftsRunIds) {
        var filter = new JpqlFilter()
                .eq("r.parentAgent.id", parentAgentId)
                .eq("r.parentConversation.id", parentConversationId)
                .eq("r." + STATUS, status)
                .gte(COL_STARTED_AT, since);
        var where = filter.toWhereClause();
        if (ftsRunIds != null) {
            if (ftsRunIds.isEmpty()) return List.of();
            where = where.isEmpty() ? "r.id IN (:fts)" : where + " AND r.id IN (:fts)";
        }
        var jpql = where.isEmpty()
                ? "SELECT r.id FROM SubagentRun r"
                : "SELECT r.id FROM SubagentRun r WHERE " + where;
        var jpaQ = JPA.em().createQuery(jpql, Long.class);
        var params = filter.paramList();
        IntStream.range(0, params.size()).forEach(i -> jpaQ.setParameter(i + 1, params.get(i)));
        if (ftsRunIds != null) jpaQ.setParameter("fts", ftsRunIds);
        return jpaQ.getResultList();
    }

    /** Bounded page size for the chunked bulk-delete hydrate → cascade loop. */
    private static final int DELETE_CHUNK = 100;

    /**
     * Cascade-delete the matching runs in bounded chunks. Each chunk re-fetches
     * its full {@link SubagentRun} rows with the same JOIN FETCH {@link #list}
     * uses (JCLAW-806) — eagerly loading the child agent that
     * {@link #deleteTerminalRuns} dereferences, so the delete path doesn't
     * re-introduce the per-row N+1. Only one chunk of entities is resident at a
     * time; RUNNING rows are still skipped by {@link #deleteTerminalRuns}.
     */
    private static int deleteRunsByIdChunked(List<Long> ids) {
        int deleted = 0;
        for (var chunk : ids.stream().gather(Gatherers.windowFixed(DELETE_CHUNK)).toList()) {
            var runs = JPA.em()
                    .createQuery("SELECT r FROM SubagentRun r " + RUN_FETCH + " WHERE r.id IN :ids", SubagentRun.class)
                    .setParameter("ids", chunk)
                    .getResultList();
            deleted += deleteTerminalRuns(runs);
        }
        return deleted;
    }

    /**
     * Map the table sort column + direction to an ORDER BY. Closed whitelist +
     * literal ASC/DESC, so no user input reaches the JPQL string. `mode` (from
     * spawn events) and `duration` (computed) aren't DB columns, so they're not
     * sortable server-side. Unknown/absent column → recency default (newest
     * first); a stable id tiebreak keeps paging deterministic.
     */
    private static String orderByClause(String sort, String dir) {
        if ("conversation".equals(sort)) {
            // dir orders the conversation groups only; runs inside a group stay newest first.
            String direction = "asc".equalsIgnoreCase(dir) ? "ASC" : "DESC";
            return "ORDER BY r.parentConversation.id " + direction + ", " + COL_STARTED_AT + " DESC, r.id ASC";
        }
        String col = switch (sort == null ? "" : sort) {
            case "id" -> "r.id";
            case "parent" -> "r.parentAgent.name";
            case "child" -> "r.childAgent.name";
            case STATUS -> "r.status";
            case "started" -> COL_STARTED_AT;
            default -> null;
        };
        if (col == null) return "ORDER BY r.startedAt DESC";
        String direction = "desc".equalsIgnoreCase(dir) ? "DESC" : "ASC";
        return "ORDER BY " + col + " " + direction + ", r.id ASC";
    }

    private static @Nullable String stringField(JsonObject obj, String key) {
        return JsonArgs.optString(obj, key);
    }

    // Deliberately not JsonArgs.optLong: that collapses a non-numeric id to null, which here
    // would drop the filter and widen a bulk delete from one parent's runs to every run.
    private static @Nullable Long longField(JsonObject obj, String key) {
        return obj.has(key) && !obj.get(key).isJsonNull() ? obj.get(key).getAsLong() : null;
    }

    /**
     * POST /api/subagent-runs/{id}/kill — kill a running subagent. Routes
     * through {@link SubagentRegistry#kill} so the behavior matches the
     * {@code /subagent kill} slash command exactly: idempotent for terminal
     * rows, emits SUBAGENT_KILL on success, returns the resulting message
     * in either case.
     */
    @RequestBody(required = true, content = @Content(schema = @Schema(implementation = KillRequest.class)))
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = KillResponse.class)))
    @Operation(summary = "Kill a running subagent")
    @AgentAccess(value = OWN_ONLY,
            reason = "an agent may kill runs it started; main reaches every agent's (JCLAW-1270)")
    public static void kill(Long id) {
        if (id == null) {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST, MISSING_RUN_ID);
            return;
        }
        // Loaded before the kill rather than after: SubagentRegistry.kill reports a missing row
        // the same way it reports a killed one, so ownership has to be judged on the row itself.
        // A miss here falls through to the registry, which owns the 404 wording.
        var target = SubagentRegistry.findRunById(id);
        if (target != null) requireOwnRun(target);
        var supplied = JsonArgs.optNonBlankString(JsonBodyReader.readJsonBody(), KEY_REASON);
        var caller = RequestPrincipal.callingAgent();
        // An agent's reason is text it chose, and main may kill any agent's run: the parent yielded on it hears only
        // the line the server builds, while the row and the event keep the reason (JF-681).
        var byWhom = caller == null ? "Killed by operator via admin page" : "Killed by agent " + caller.name;
        var reason = supplied != null ? supplied : byWhom;
        var result = SubagentRegistry.kill(id, reason, caller == null ? reason : byWhom);
        if (!result.killed() && result.finalStatus() == null) {
            // Row not found — surface as 404 so the admin page can present
            // it as a stale-cache hint rather than a generic failure.
            ApiResponses.error(404, ApiResponses.NOT_FOUND, result.message());
            return;
        }
        renderJSON(gson.toJson(new KillResponse(
                result.killed(),
                result.finalStatus() != null ? result.finalStatus().name() : null,
                result.message())));
    }

    /**
     * JCLAW-662: GET /api/subagent-runs/{id}/steps — the ordered, persisted step
     * transcript for a coding-harness run. Returns the child-Conversation
     * {@code codingrun_step} rows (stamped by
     * {@link tools.SubagentAcpRunner#dispatchHarnessEvent}) oldest-first — insertion
     * order equals {@code seq} order since each step is persisted as it streams
     * in — so a client that reconnects mid-run can replay what it missed and then
     * resume tailing the live {@link services.NotificationBus} rail.
     */
    @ApiResponse(responseCode = "200", content = @Content(array = @ArraySchema(schema = @Schema(implementation = StepView.class))))
    @Operation(summary = "Ordered persisted step transcript for a subagent coding run")
    @AgentAccess(value = OWN_ONLY,
            reason = "a run's steps are its transcript, read only by the agent that started it; main reaches every agent's")
    public static void steps(Long id) {
        if (id == null) {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST, MISSING_RUN_ID);
            return;
        }
        var run = SubagentRegistry.findRunById(id);
        if (run == null) {
            ApiResponses.error(404, ApiResponses.NOT_FOUND, "Run " + id + " not found.");
            return;
        }
        requireOwnRun(run);
        if (run.childConversation == null) {
            renderJSON("[]");
            return;
        }
        List<Message> rows = Message.find(
                "conversation = ?1 AND messageKind = ?2 ORDER BY id ASC",
                run.childConversation, SubagentSpawnTool.MESSAGE_KIND_CODINGRUN_STEP).fetch();
        var result = rows.stream().map(ApiSubagentRunsController::toStepView).toList();
        renderJSON(gson.toJson(result));
    }

    // ----- internals -----

    /** Project a persisted step row into its view — seq/kind live in the JSON metadata, text in content. */
    private static StepView toStepView(Message m) {
        int seq = 0;
        String kind = null;
        if (m.metadata != null) {
            try {
                var obj = JsonParser.parseString(m.metadata).getAsJsonObject();
                if (obj.has("seq") && !obj.get("seq").isJsonNull()) seq = obj.get("seq").getAsInt();
                if (obj.has("kind") && !obj.get("kind").isJsonNull()) kind = obj.get("kind").getAsString();
            } catch (Exception _) {
                // Malformed metadata — fall through with defaults; the row still
                // renders its content in transcript order.
            }
        }
        return new StepView(seq, kind, m.content,
                m.createdAt != null ? m.createdAt.toString() : null);
    }

    private static Map<Long, String> collectModesForRuns(List<SubagentRun> runs) {
        if (runs.isEmpty()) return Map.of();
        var ids = runs.stream().map(r -> r.id).filter(Objects::nonNull).toList();
        if (ids.isEmpty()) return Map.of();

        // JCLAW-400: bound the SUBAGENT_SPAWN scan to this page's run ids, one `details LIKE` each.
        // The payload renders the id as a quoted string (`"run_id":"<id>"`, see
        // EventLogger.subagentDetails), so the trailing quote keeps id 5 from matching id 50, and
        // numeric ids carry no LIKE wildcards.
        var likeClauses = new ArrayList<String>(ids.size());
        var params = new ArrayList<Object>(ids.size() + 1);
        params.add("SUBAGENT_SPAWN");
        int idx = 2;
        for (var id : ids) {
            likeClauses.add("details LIKE ?" + idx++);
            params.add("%\"" + KEY_RUN_ID + "\":\"" + id + "\"%");
        }
        String jpql = "category = ?1 AND (" + String.join(" OR ", likeClauses)
                + ") ORDER BY timestamp DESC";
        @SuppressWarnings("unchecked")
        List<EventLog> events = EventLog.find(jpql, params.toArray()).fetch();
        var idSet = new HashSet<>(ids);
        var result = new HashMap<Long, String>();
        for (var ev : events) {
            applySpawnEventMode(ev, idSet, result);
        }
        return result;
    }

    /** Parse one SUBAGENT_SPAWN details payload and populate the run→mode map (most-recent wins). */
    private static void applySpawnEventMode(EventLog ev, Set<Long> idSet, Map<Long, String> result) {
        if (ev.details == null) return;
        try {
            var obj = JsonParser.parseString(ev.details).getAsJsonObject();
            var rawId = JsonArgs.optString(obj, KEY_RUN_ID);
            if (rawId == null) return;
            Long parsedId = parseLongOrNull(rawId);
            if (parsedId == null) return;
            if (!idSet.contains(parsedId)) return;
            if (result.containsKey(parsedId)) return; // keep first (most recent due to ORDER BY)
            var mode = JsonArgs.optString(obj, "mode");
            if (mode != null) result.put(parsedId, mode);
        } catch (Exception _) {
            // Malformed details — skip, the row simply won't carry a mode.
        }
    }

    /** Long.parseLong wrapped to return null on malformed input — keeps applySpawnEventMode free of nested try blocks. */
    private static @Nullable Long parseLongOrNull(String raw) {
        try {
            return Long.parseLong(raw);
        } catch (NumberFormatException _) {
            return null;
        }
    }
}
