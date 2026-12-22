package controllers;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import jakarta.persistence.Query;
import memory.MemoryStoreFactory;
import memory.MemoryVectorSettings;
import models.CompressionMetric;
import models.LatencyMetric;
import org.jspecify.annotations.Nullable;
import play.db.jpa.JPA;
import play.mvc.Before;
import play.mvc.Controller;
import play.mvc.Util;
import play.mvc.results.Result;
import services.CompressionMetrics;
import services.ConfigService;
import services.EventLogger;
import services.LoadTestHarness;
import services.LoadTestRunner;
import services.SubscriptionValue;
import services.Tx;
import tools.LoadTestSleepTool;
import utils.ApiResponses;
import utils.AppClock;
import utils.DbPoolStats;
import utils.HttpFactories;
import utils.JvmStats;
import utils.LatencyStats;
import utils.LogFootprint;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.TreeSet;

import static controllers.AgentAccess.Level.OPEN;
import static controllers.AgentAccess.Level.OPERATOR_ONLY;
import static controllers.AgentAccess.Level.OWN_ONLY;
import static utils.GsonHolder.GSON;

/**
 * Runtime observability endpoints. The live histograms reset
 * on JVM restart or via {@link #resetLatency()}. Includes an auth-gated
 * load-test harness that uses an in-process mock LLM provider.
 *
 * <p>Two distinct auth guards apply, scoped via {@link Before}{@code (only=...)}
 * filters because Play 1.x's {@code @With} annotation is class-level only
 * (cannot be applied per-action):
 * <ul>
 *   <li>{@link AuthCheck#checkAuthentication} on the latency endpoints —
 *       standard admin session check, same as the rest of the API.</li>
 *   <li>{@link LoadtestAuthCheck#checkLoadtestAuth} on the loadtest
 *       endpoints — loopback origin plus X-Loadtest-Auth header
 *       containing application.secret. Required because the loadtest
 *       pipeline has no plaintext admin password to authenticate with
 *       after commit caf9422 (JCLAW-181).</li>
 * </ul>
 *
 * <p>The interceptor methods below delegate to the canonical static
 * checks so the gating logic stays single-sourced; this controller is
 * just selecting which gate runs for which action.
 */
public class ApiMetricsController extends Controller {

    private static final String KEY_PROMPTS = "prompts";
    private static final String KEY_SINCE = "since";
    private static final String KEY_VALUE = "value";
    private static final String STATUS_RESET = "reset";
    private static final String READ_INSTANCE_METRICS = "read the instance's metrics";

    /** Latency-store channel for the SPA's own INP reports; never part of a chat turn. */
    static final String BROWSER_CHANNEL = "browser";
    static final String INP_SEGMENT = "inp";
    // web.dev's "good" INP bound; slower reports are logged with their attribution.
    private static final double INP_GOOD_MS = 200;
    private static final double INP_MAX_MS = 60_000;

    // NB: `only` is an allowlist, so an action omitted here is served UNAUTHENTICATED.
    @Before(only = {"latency", "resetLatency", "latencyRows", "clearLatencyRows", "webVitals",
            "cost", "resetCost", "compression", "compressionRows", "resetCompression", "dbPool", "jvm", "logs", "purgeLogs"})
    static void requireAdminSession() {
        AuthCheck.checkAuthentication();
    }

    @Before(only = {"loadtest", "stopLoadtest", "cleanLoadtest"})
    static void requireLoadtestAuth() {
        LoadtestAuthCheck.checkLoadtestAuth();
    }

    public record StatusResponse(String status) {}

    public record CostRow(String timestamp, Long agentId, String channelType, String usageJson,
                          String modelProvider) {}

    /**
     * {@code resetAt} is the Chat Cost reset point, absent until the first reset; {@code since} never precedes it.
     * {@code subscriptions} holds each subscription's fee and value over 7 days, 30 days and all time, fleet-wide
     * whatever {@code since} and the filters are (JF-1353); empty for an agent other than main.
     */
    public record CostResponse(String since, @Nullable String resetAt, List<CostRow> rows,
                               List<SubscriptionValue.ProviderValue> subscriptions) {}

    public record CompressionTypeTotal(@Nullable String contentType, long tokensBefore, long tokensAfter) {}

    public record CompressionAlgorithmTotal(@Nullable String algorithm, long count, long tokensBefore,
                                            long tokensAfter) {}

    /** Distinct results a tool's compressions carried, and how many of them a fetch-back hit returned. */
    public record CompressionToolTotal(String tool, long compressed, long fetched) {}

    /**
     * The Chat Compression panel's figures for one window and filter. {@code agents} and {@code channels}
     * list the whole window whatever the filter, so the panel's selects keep every choice.
     */
    public record CompressionResponse(String since, List<String> agents, List<String> channels,
                                      long compressions, long tokensBefore, long tokensAfter, long inflationGuards,
                                      long ccrRetrievals, long ccrHits, List<CompressionTypeTotal> byType,
                                      List<CompressionAlgorithmTotal> byAlgorithm, List<CompressionToolTotal> byTool) {}

    public record CompressionRow(long id, String timestamp, @Nullable String agentId, @Nullable String channel,
                                 @Nullable String contentType, @Nullable String algorithm, int tokensBefore,
                                 int tokensAfter, String kind, @Nullable Boolean ccrHit, @Nullable String toolName,
                                 @Nullable String resultHash) {}

    /** {@code nextBefore} is the {@code before} that reads the next page; null when no row remains. */
    public record CompressionRowsPage(String since, List<CompressionRow> rows, @Nullable Long nextBefore) {}

    /**
     * A row runs to about 800 characters at its longest, so a full page stays under
     * {@link tools.JClawApiTool#MAX_RESPONSE_CHARS}; {@link PagedJpqlQuery#MAX_LIMIT} would not.
     */
    static final int COMPRESSION_ROWS_DEFAULT_LIMIT = 25;
    static final int COMPRESSION_ROWS_MAX_LIMIT = 50;

    /**
     * Loadtest response schema descriptor (JCLAW-278). Used solely for OpenAPI
     * spec generation — the actual response is built as a JsonObject below so
     * the conditional fields (turnBuckets, serverSegments, provider, model,
     * baseline, subscriberCost, compareOrder) are emitted only when populated, matching the historical wire format.
     *
     * @param path               {@code turn} or {@code stream}, the path this run's turns took
     * @param totalRequests      total requests issued in the run
     * @param successCount       requests that returned a successful response
     * @param errorCount         requests that errored
     * @param queuedCount        turns whose start was answered {@code queued}, which then ran when they drained
     * @param wallClockMs        end-to-end wall-clock duration in ms
     * @param avgPerRequestMs    average per-request duration in ms
     * @param minPerRequestMs    fastest per-request duration in ms
     * @param maxPerRequestMs    slowest per-request duration in ms
     * @param avgTtftMs          average time-to-first-token in ms
     * @param clientTtftMeanMs   mean client-measured time-to-first-token in ms
     * @param clientDurationMeanMs mean client-measured duration of a successful turn in ms
     * @param avgResponseTokens  mean completion-token count per request
     * @param avgReasoningTokens mean reasoning-token count per request
     * @param avgTokensPerSec    mean throughput (tokens/sec)
     * @param provider           provider name when the run pinned a single
     *                           provider; absent otherwise
     * @param model              model id when the run pinned a single model;
     *                           absent otherwise
     * @param turnBuckets        per-turn breakdown buckets used by the chart UI
     * @param serverSegments     server-side segment breakdown (queue wait,
     *                           prompt build, etc.) when available
     * @param baseline           with {@code "path":"compare"}, the run on {@code stream} this one is compared with
     * @param subscriberCost     with {@code "path":"compare"}, what delivering frames to a subscriber cost, measure by
     *                           measure
     * @param compareOrder       with {@code "path":"compare"}, the paths in the order they ran
     */
    public record LoadtestResponse(String path, int totalRequests, int successCount, int errorCount, int queuedCount,
                                   long wallClockMs, long avgPerRequestMs, long minPerRequestMs,
                                   long maxPerRequestMs, long avgTtftMs, long clientTtftMeanMs,
                                   long clientDurationMeanMs, int avgResponseTokens,
                                   int avgReasoningTokens, double avgTokensPerSec,
                                   String provider, String model,
                                   List<LoadTestRunner.TurnBucket> turnBuckets,
                                   List<LoadTestRunner.SegmentBreakdown> serverSegments,
                                   @Nullable LoadtestResponse baseline,
                                   List<LoadTestRunner.SubscriberCost> subscriberCost,
                                   List<String> compareOrder) {}

    /** GET /api/metrics/latency — JSON snapshot of segment histograms.
     *  Returns the raw {@code LatencyStats.snapshot()} JSON tree which has a
     *  dynamic shape (one entry per segment); not annotated with a fixed
     *  schema since the shape is dictated at runtime by the segments that
     *  have observed traffic. */
    @Operation(summary = "Snapshot latency segment histograms as JSON")
    @AgentAccess(value = OPEN, reason = "the operator and main only (JF-292): the live histograms merge every agent's turns")
    public static void latency() {
        RequestPrincipal.requireOperatorOrMain(READ_INSTANCE_METRICS);
        renderJSON(LatencyStats.snapshot().toString());
    }

    /** DELETE /api/metrics/latency — reset histograms. */
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = StatusResponse.class)))
    @Operation(summary = "Reset latency segment histograms")
    @AgentAccess(value = OPERATOR_ONLY, reason = "discards the operator's latency histograms")
    public static void resetLatency() {
        LatencyStats.reset();
        renderJSON(GSON.toJson(new StatusResponse(STATUS_RESET)));
    }

    /**
     * GET /api/metrics/latency/rows — windowed, persisted latency samples (JCLAW-515),
     * aggregated server-side into the same {@code {segment: histogram}} shape the live
     * snapshot ({@link #latency()}) emits per channel, so the Chat Performance dashboard
     * can window (7d/30d/All via {@code since}) and filter by agent and channel — the
     * dimensions the in-memory histogram can't provide.
     *
     * <p>Query params: {@code since} (ISO-8601 lower bound; default 30d), {@code agentId}
     * and {@code channel} (optional filters). Response: {@code {"since": ISO, "channels":
     * [...], "segments": {segment: histogramJson}}}. {@code channels} lists every channel
     * present in the window (ignoring the channel filter) so the dropdown can populate;
     * {@code segments} aggregates only the rows matching the channel filter — all channels
     * when omitted, with percentiles recomputed from raw samples (not merged).
     */
    @Operation(summary = "Windowed latency percentiles by segment, filterable by agent and channel; an agent "
            + "other than main reads only its own turns")
    @AgentAccess(OWN_ONLY)
    public static void latencyRows() {
        Instant since = parseSinceParam(params.get(KEY_SINCE));
        var agentId = pinnedAgent(optionalParam("agentId"));
        var channelParam = params.get("channel");
        var channel = (channelParam != null && !channelParam.isBlank()) ? channelParam : null;

        // One query: window + agent filter (NOT channel). Derive the channel list from
        // all fetched rows so the dropdown populates; aggregate only the channel-matching
        // subset so percentiles are recomputed from raw samples rather than merged.
        //
        // Scalar projection (mirrors cost() below): this is the highest-volume table
        // over a 30-day default window, and only three columns are read per row, so
        // select (channel, segment, latencyMs) directly instead of hydrating full
        // LatencyMetric entities.
        var jpql = new StringBuilder(
                "SELECT m.channel, m.segment, m.latencyMs FROM LatencyMetric m WHERE m.createdAt >= ?1");
        if (agentId != null) jpql.append(" AND m.agentId = ?2");
        var query = JPA.em().createQuery(jpql.toString(), Object[].class);
        query.setParameter(1, since);
        if (agentId != null) query.setParameter(2, agentId);
        var rows = query.getResultList();

        var channels = new TreeSet<String>();
        var bySegment = new LinkedHashMap<String, List<Long>>();
        for (var r : rows) {
            var rowChannel = (String) r[0];
            var segment = (String) r[1];
            var latencyMs = (Long) r[2];
            if (rowChannel != null) channels.add(rowChannel);
            // INP is not a stage of the chat chain, so it shows only when its channel is picked.
            boolean included = channel == null ? !BROWSER_CHANNEL.equals(rowChannel) : channel.equals(rowChannel);
            if (included) {
                bySegment.computeIfAbsent(segment, _ -> new ArrayList<>()).add(latencyMs);
            }
        }

        var resp = new JsonObject();
        resp.addProperty(KEY_SINCE, since.toString());
        resp.add("channels", GSON.toJsonTree(channels));
        resp.add("segments", LatencyStats.aggregate(bySegment));
        renderJSON(resp.toString());
    }

    /**
     * POST /api/metrics/web-vitals — one Interaction to Next Paint report from the SPA's
     * web-vitals reporter. The value is persisted under {@link #BROWSER_CHANNEL} so the Chat
     * Performance dashboard windows it like any other segment. It bypasses
     * {@link LatencyStats#record}, which would also export it as a chat-turn segment.
     */
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = StatusResponse.class)))
    @Operation(summary = "Record an Interaction to Next Paint report from the browser")
    @AgentAccess(value = OPERATOR_ONLY, reason = "records the operator's own browser timings")
    public static void webVitals() {
        var body = JsonBodyReader.readJsonBody();
        if (body == null || !"INP".equals(JsonBodyReader.optString(body, "name", true))
                || !body.has(KEY_VALUE) || body.get(KEY_VALUE).isJsonNull()) {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST, "Expected an INP report with a value");
            return;
        }
        // Every field is validated before the save: a 400 Result does not roll the save back.
        double value = readMs(body, KEY_VALUE);
        double inputDelay = readMs(body, "inputDelay");
        double processing = readMs(body, "processingDuration");
        double presentation = readMs(body, "presentationDelay");
        if (value > INP_MAX_MS) {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST, "'value' is out of range");
            return;
        }
        long ms = Math.round(value);
        // Saved in this request's transaction rather than via LatencyMetricRecorder: a session
        // sends a handful, and that queue exists to keep saves off the chat-turn path.
        var row = new LatencyMetric();
        row.channel = BROWSER_CHANNEL;
        row.segment = INP_SEGMENT;
        row.latencyMs = ms;
        row.save();
        if (value > INP_GOOD_MS) {
            EventLogger.warn(BROWSER_CHANNEL, slowInpMessage(ms,
                    JsonBodyReader.optString(body, "route", true),
                    JsonBodyReader.optString(body, "interactionType", true),
                    JsonBodyReader.optString(body, "interactionTarget", true),
                    inputDelay, processing, presentation));
        }
        renderJSON(GSON.toJson(new StatusResponse("recorded")));
    }

    /** The event-log line for an INP report slower than the "good" bound; client strings are clipped. */
    @Util
    public static String slowInpMessage(long ms, @Nullable String route, @Nullable String interactionType,
                                        @Nullable String target, double inputDelay, double processing,
                                        double presentation) {
        return "INP %d ms on %s: %s on %s (input %d, processing %d, presentation %d ms)".formatted(ms,
                clip(route, 120), clip(interactionType, 16), clip(target, 200),
                Math.round(inputDelay), Math.round(processing), Math.round(presentation));
    }

    /** A non-negative millisecond field; absent reads as 0, anything else non-numeric is a 400. */
    private static double readMs(JsonObject body, String key) {
        if (!body.has(key) || body.get(key).isJsonNull()) return 0;
        double v;
        try {
            v = body.get(key).getAsDouble();
        } catch (Exception _) {
            v = Double.NaN;
        }
        if (!Double.isFinite(v) || v < 0) {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST, "Invalid duration for '" + key + "'");
        }
        return v;
    }

    private static String clip(@Nullable String s, int max) {
        if (s == null) return "?";
        return s.length() > max ? s.substring(0, max) + "…" : s;
    }

    /** DELETE /api/metrics/latency/rows — clear the persisted latency time-series (JCLAW-515). */
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = StatusResponse.class)))
    @Operation(summary = "Clear persisted latency metric rows")
    @AgentAccess(value = OPERATOR_ONLY, reason = "discards the operator's persisted latency rows")
    public static void clearLatencyRows() {
        LatencyMetric.deleteAll();
        renderJSON(GSON.toJson(new StatusResponse(STATUS_RESET)));
    }

    /**
     * GET /api/metrics/compression — the Chat Compression panel's totals since {@code since} (ISO-8601,
     * default 30 days back), summed from the hourly rollup and the raw rows of the window's partial first
     * hour, so the work grows with hours and groups rather than with events (JF-139, JF-659).
     *
     * <p>{@code agentId} filters everything; {@code channel} filters compressions and inflation guards
     * only, because a fetch-back records no channel. A tool's fetch-backs are the distinct results its
     * compressions carried that a fetch-back hit returned, so a result recompressed every round counts
     * once; rows saved before the tool and result were recorded count in the totals but not per tool.
     * Ratios, ordering and alert thresholds are the panel's.
     */
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = CompressionResponse.class)))
    @Operation(summary = "Compression totals; query params: since (ISO-8601, default 30 days back), agentId, channel; "
            + "an agent other than main reads only its own")
    @AgentAccess(OWN_ONLY)
    public static void compression() {
        var filter = new CompressionFilter(parseSinceParam(params.get(KEY_SINCE)),
                pinnedAgent(optionalParam("agentId")), optionalParam("channel"));
        renderJSON(GSON.toJson(compressionTotals(filter, pinnedAgent(null))));
    }

    /**
     * GET /api/metrics/compression/rows — the raw compression events since {@code since}, newest first.
     * {@code limit} defaults to {@value #COMPRESSION_ROWS_DEFAULT_LIMIT} and is clamped to
     * {@value #COMPRESSION_ROWS_MAX_LIMIT}; pass a page's {@code nextBefore} as {@code before} to read
     * the next one.
     */
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = CompressionRowsPage.class)))
    @Operation(summary = "Raw compression events, newest first; query params: since, limit (25, max 50),"
            + " before (a page's nextBefore, sent with the same since); an agent other than main reads only its own")
    @AgentAccess(OWN_ONLY)
    @SuppressWarnings("java:S2077") // the JPQL is constant fragments; every value is bound
    public static void compressionRows() {
        Instant since = parseSinceParam(params.get(KEY_SINCE));
        Long before = parseOptionalLong("before");
        Long limit = parseOptionalLong("limit");
        int size = limit == null || limit <= 0
                ? COMPRESSION_ROWS_DEFAULT_LIMIT : (int) Math.min(limit, COMPRESSION_ROWS_MAX_LIMIT);
        // In the query, so the page size counts the caller's rows and not the ones it may not see.
        var own = pinnedAgent(null);

        var query = JPA.em().createQuery("SELECT m FROM CompressionMetric m WHERE m.createdAt >= :since"
                        + (before != null ? " AND m.id < :before" : "")
                        + (own != null ? " AND m.agentId = :agentId" : "")
                        + " ORDER BY m.id DESC", CompressionMetric.class)
                .setParameter(KEY_SINCE, since)
                .setMaxResults(size + 1);
        if (before != null) query.setParameter("before", before);
        if (own != null) query.setParameter("agentId", own);
        var events = query.getResultList();

        var rows = new ArrayList<CompressionRow>(Math.min(events.size(), size));
        for (var m : events.subList(0, Math.min(events.size(), size))) {
            rows.add(new CompressionRow(m.id, m.createdAt.toString(), m.agentId, m.channel, m.contentType,
                    m.algorithm, m.tokensBefore, m.tokensAfter, m.kind.name(), m.ccrHit, m.toolName, m.resultHash));
        }
        Long nextBefore = events.size() > size ? events.get(size - 1).id : null;
        renderJSON(GSON.toJson(new CompressionRowsPage(since.toString(), rows, nextBefore)));
    }

    private record CompressionFilter(Instant since, @Nullable String agentId, @Nullable String channel) {

        /** The window's first whole hour: the rollup answers from it on, and the raw rows before it. */
        Instant wholeHours() {
            var hour = since.truncatedTo(ChronoUnit.HOURS);
            return hour.equals(since) ? since : hour.plus(1, ChronoUnit.HOURS);
        }
    }

    /** Where a total's rows come from: the rollup's whole hours, or the raw rows of the window's partial first hour. */
    private enum CompressionSource {
        ROLLUP("CompressionRollup", "SUM(r.events)", "r.hourStart >= :from"),
        PARTIAL_HOUR("CompressionMetric", "COUNT(r)", "r.createdAt >= :since AND r.createdAt < :from");

        final String entity;
        final String count;
        final String window;

        CompressionSource(String entity, String count, String window) {
            this.entity = entity;
            this.count = count;
            this.window = window;
        }

        void bindWindow(Query query, CompressionFilter f) {
            query.setParameter("from", f.wholeHours());
            if (this == PARTIAL_HOUR) query.setParameter(KEY_SINCE, f.since());
        }
    }

    private static final Comparator<@Nullable String> NULLS_FIRST = Comparator.nullsFirst(Comparator.naturalOrder());

    /** Running sums for one content type or algorithm. */
    private static final class CompressionSums {
        long count;
        long tokensBefore;
        long tokensAfter;

        void add(@Nullable Object count, @Nullable Object tokensBefore, @Nullable Object tokensAfter) {
            this.count += asLong(count);
            this.tokensBefore += asLong(tokensBefore);
            this.tokensAfter += asLong(tokensAfter);
        }
    }

    /** @param own the agent the selects' choices are limited to, or null for the operator and main, who get the whole window */
    @SuppressWarnings("java:S2077") // the JPQL is constant fragments; every value is bound
    private static CompressionResponse compressionTotals(CompressionFilter f, @Nullable String own) {
        var agents = new TreeSet<String>();
        var channels = new TreeSet<String>();
        var byType = new HashMap<@Nullable String, CompressionSums>();
        var byAlgorithm = new HashMap<@Nullable String, CompressionSums>();
        var all = new CompressionSums();
        long guards = 0;
        long retrievals = 0;
        long hits = 0;
        for (var source : CompressionSource.values()) {
            // A kind at a time, so each read seeks the kind and time index: without the kind, H2 scanned all
            // 723,411 raw rows, about 500 ms, even when the partial hour was empty.
            for (var kind : CompressionMetric.Kind.values()) {
                var choices = JPA.em().createQuery("SELECT DISTINCT r.agentId, r.channel FROM " + source.entity + " r"
                                + " WHERE r.kind = :kind AND " + source.window
                                + (own != null ? " AND r.agentId = :agentId" : ""),
                        Object[].class);
                choices.setParameter("kind", kind);
                source.bindWindow(choices, f);
                if (own != null) choices.setParameter("agentId", own);
                for (var r : choices.getResultList()) {
                    if (r[0] != null) agents.add((String) r[0]);
                    if (r[1] != null) channels.add((String) r[1]);
                }
            }

            for (var o : compressionQuery(source, "SELECT r.contentType, r.algorithm, %s, SUM(r.tokensBefore),"
                    + " SUM(r.tokensAfter)", CompressionMetric.Kind.COMPRESSION, f, true,
                    " GROUP BY r.contentType, r.algorithm").getResultList()) {
                var r = (Object[]) o;
                all.add(r[2], r[3], r[4]);
                byType.computeIfAbsent((String) r[0], _ -> new CompressionSums()).add(r[2], r[3], r[4]);
                byAlgorithm.computeIfAbsent((String) r[1], _ -> new CompressionSums()).add(r[2], r[3], r[4]);
            }

            guards += asLong(compressionQuery(source, "SELECT %s", CompressionMetric.Kind.INFLATION_GUARD, f, true, "")
                    .getSingleResult());

            for (var o : compressionQuery(source, "SELECT r.ccrHit, %s", CompressionMetric.Kind.CCR_RETRIEVAL, f,
                    false, " GROUP BY r.ccrHit").getResultList()) {
                var r = (Object[]) o;
                retrievals += asLong(r[1]);
                if (Boolean.TRUE.equals(r[0])) hits += asLong(r[1]);
            }
        }

        return new CompressionResponse(f.since().toString(), List.copyOf(agents), List.copyOf(channels),
                all.count, all.tokensBefore, all.tokensAfter, guards, retrievals, hits,
                byType.entrySet().stream().sorted(Map.Entry.comparingByKey(NULLS_FIRST))
                        .map(e -> new CompressionTypeTotal(e.getKey(), e.getValue().tokensBefore,
                                e.getValue().tokensAfter))
                        .toList(),
                byAlgorithm.entrySet().stream().sorted(Map.Entry.comparingByKey(NULLS_FIRST))
                        .map(e -> new CompressionAlgorithmTotal(e.getKey(), e.getValue().count,
                                e.getValue().tokensBefore, e.getValue().tokensAfter))
                        .toList(),
                compressionToolTotals(f));
    }

    /**
     * One kind's rows in {@code source}'s part of the window; {@code select} takes the source's count for its
     * {@code %s}, and {@code byChannel} false leaves the channel filter out.
     */
    @SuppressWarnings("java:S2077") // the JPQL is constant fragments; every value is bound
    private static Query compressionQuery(CompressionSource source, String select, CompressionMetric.Kind kind,
                                          CompressionFilter f, boolean byChannel, String groupBy) {
        var channel = byChannel ? f.channel() : null;
        var query = JPA.em().createQuery(select.formatted(source.count) + " FROM " + source.entity + " r"
                + " WHERE r.kind = :kind AND " + source.window
                + (f.agentId() != null ? " AND r.agentId = :agentId" : "")
                + (channel != null ? " AND r.channel = :channel" : "")
                + groupBy);
        query.setParameter("kind", kind);
        source.bindWindow(query, f);
        if (f.agentId() != null) query.setParameter("agentId", f.agentId());
        if (channel != null) query.setParameter("channel", channel);
        return query;
    }

    /**
     * Distinct (tool, result) pairs among the compressions, each tested against the fetch-back hits, from the
     * rollup's whole hours and the raw rows of the partial first one. Joining the pairs to the distinct hit
     * results took over 60 s with an agent filter, because H2 reruns a joined derived table per outer row and
     * the agent index makes each rerun scan that agent's whole window; an {@code IN} over a {@code UNION} of the
     * two sources' hits is rerun per pair too (6.2 s for 30 days on 723,400 events, against 48 ms for two
     * {@code IN}s), so each source's hits get their own.
     */
    @SuppressWarnings("java:S2077") // the SQL is constant fragments; every value is bound
    private static List<CompressionToolTotal> compressionToolTotals(CompressionFilter f) {
        var agent = f.agentId() != null ? " AND agent_id = :agentId" : "";
        var channel = f.channel() != null ? " AND channel = :channel" : "";
        var rollup = " FROM compression_rollups WHERE hour_start >= :from";
        var partialHour = " FROM compression_metrics WHERE created_at >= :since AND created_at < :from";
        var hits = " AND kind = :retrieval AND ccr_hit = TRUE AND result_hash IS NOT NULL" + agent;
        var pairs = " AND kind = :compression AND tool_name IS NOT NULL AND result_hash IS NOT NULL" + agent + channel;
        var query = JPA.em().createNativeQuery("SELECT tool_name, COUNT(*), SUM(CASE"
                + " WHEN result_hash IN (SELECT result_hash" + rollup + hits + ")"
                + " OR result_hash IN (SELECT result_hash" + partialHour + hits + ") THEN 1 ELSE 0 END)"
                + " FROM (SELECT tool_name, result_hash" + rollup + pairs
                + " UNION SELECT tool_name, result_hash" + partialHour + pairs + ") pairs"
                + " GROUP BY tool_name");
        query.setParameter("retrieval", CompressionMetric.Kind.CCR_RETRIEVAL.name());
        query.setParameter("compression", CompressionMetric.Kind.COMPRESSION.name());
        query.setParameter(KEY_SINCE, f.since());
        query.setParameter("from", f.wholeHours());
        if (f.agentId() != null) query.setParameter("agentId", f.agentId());
        if (f.channel() != null) query.setParameter("channel", f.channel());

        var tools = new ArrayList<CompressionToolTotal>();
        for (var o : query.getResultList()) {
            var r = (Object[]) o;
            tools.add(new CompressionToolTotal((String) r[0], asLong(r[1]), asLong(r[2])));
        }
        tools.sort(Comparator.comparing(CompressionToolTotal::tool));
        return tools;
    }

    // COUNT and SUM come back as Long from JPQL and as the dialect's integer type from native SQL.
    private static long asLong(@Nullable Object value) {
        return value == null ? 0 : ((Number) value).longValue();
    }

    private static @Nullable String optionalParam(String key) {
        var value = params.get(key);
        return value == null || value.isBlank() ? null : value;
    }

    /**
     * The agent a metrics read is filtered to: the caller's own id for an agent other than
     * {@code main}, whatever it asked for, and {@code requested} for the operator and {@code main}
     * (JF-292). A string, as the metric tables store the id.
     */
    private static @Nullable String pinnedAgent(@Nullable String requested) {
        var own = RequestPrincipal.scopedAgentId(null);
        return own != null ? String.valueOf(own) : requested;
    }

    @SuppressWarnings("java:S2259")
    private static @Nullable Long parseOptionalLong(String key) {
        var value = optionalParam(key);
        if (value == null) return null;
        try {
            return Long.parseLong(value.strip());
        } catch (NumberFormatException _) {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST, "Invalid '" + key + "' — must be an integer");
            throw ApiResponses.unreachable();
        }
    }

    /**
     * JCLAW-772: current HikariCP pool occupancy. Added because nothing exposed the pool,
     * so "is a connection pinned for the duration of a stream?" could not be answered from
     * a running install at all. {@code awaiting} is the field that signals exhaustion —
     * a sustained non-zero value means callers are blocking on {@code db.pool.timeout}.
     */
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = DbPoolStats.class)))
    @Operation(summary = "Current HikariCP connection-pool occupancy (active, idle, total, awaiting, max)")
    @AgentAccess(value = OPEN, reason = "the operator and main only (JF-292): the host's connection pool")
    public static void dbPool() {
        RequestPrincipal.requireOperatorOrMain(READ_INSTANCE_METRICS);
        var stats = DbPoolStats.snapshot();
        if (stats.isEmpty()) {
            ApiResponses.error(503, ApiResponses.POOL_UNAVAILABLE,
                    "The configured DataSource is not a HikariCP pool, so occupancy cannot be read.");
            throw ApiResponses.unreachable();
        }
        renderJSON(GSON.toJson(stats.get()));
    }

    /**
     * JCLAW-1057: JVM runtime state for the Maintenance panel. Nothing exposed heap,
     * non-heap or process RSS before this, so "how much memory is this instance actually
     * using?" could not be answered from a running install without a shell.
     *
     * <p>Always renders: unlike the pool, every figure here degrades to null or -1
     * individually rather than the snapshot as a whole becoming unavailable.
     */
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = JvmStats.class)))
    @Operation(summary = "JVM runtime state (heap, non-heap, RSS, GC, threads, uptime, CPU)")
    @AgentAccess(value = OPEN, reason = "the operator and main only (JF-292): the host's memory, threads and CPU")
    public static void jvm() {
        RequestPrincipal.requireOperatorOrMain(READ_INSTANCE_METRICS);
        renderJSON(GSON.toJson(JvmStats.snapshot()));
    }

    /**
     * JCLAW-1057: disk taken by {@code logs/}. The live file is capped by the rollover
     * and was never the problem; the archives are, and nothing surfaced them — 97 MB
     * across 70 unpruned files had accumulated before the retention fix, invisible from
     * the UI.
     */
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = LogFootprint.class)))
    @Operation(summary = "Disk used by the log directory (live file, archives, total)")
    @AgentAccess(value = OPEN, reason = "the operator and main only (JF-292): the host's log directory")
    public static void logs() {
        RequestPrincipal.requireOperatorOrMain(READ_INSTANCE_METRICS);
        renderJSON(GSON.toJson(LogFootprint.snapshot()));
    }

    /**
     * DELETE /api/metrics/logs — remove the rolled-over archives.
     *
     * <p>Retention already deletes them after 30 days; this is for reclaiming the disk
     * now, which matters on an instance that accumulated a backlog before the retention
     * fix. Only archives go — see {@link LogFootprint#purgeArchives()} for why the live
     * file is excluded rather than merely skipped by name.
     */
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = LogFootprint.Purged.class)))
    @Operation(summary = "Delete rolled-over log archives, keeping the current log file")
    @AgentAccess(value = OPERATOR_ONLY,
            reason = "deletes rolled-over log archives -- the record of what an agent did")
    public static void purgeLogs() {
        renderJSON(GSON.toJson(LogFootprint.purgeArchives()));
    }

    /** DELETE /api/metrics/compression — clear all recorded compression metrics. */
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = StatusResponse.class)))
    @Operation(summary = "Reset (delete) all compression metrics")
    @AgentAccess(value = OPERATOR_ONLY, reason = "discards the operator's compression metrics")
    public static void resetCompression() {
        CompressionMetrics.reset();
        renderJSON(GSON.toJson(new StatusResponse(STATUS_RESET)));
    }

    /**
     * GET /api/metrics/cost — raw per-turn cost rows for client-side aggregation.
     *
     * <p>Returns one row per assistant message with embedded {@code usageJson}
     * + agent and channel context. The frontend aggregates across rows via the
     * existing {@code computeUsageCostBreakdown} helpers in
     * {@code utils/usage-cost.ts} — keeps cost math single-sourced (already
     * battle-tested by the conversation-detail per-turn display).
     *
     * <p>Query params:
     * <ul>
     *   <li>{@code since} — ISO-8601 instant lower bound (inclusive). Default:
     *       30 days before now. The frontend's window selector (7d/30d/all-time)
     *       drives this.</li>
     *   <li>{@code agentId}, {@code channelType} — optional server-side filters.
     *       The dashboard does interactive filter changes client-side from a
     *       single window load, so these are only used by callers that want a
     *       narrower payload (e.g. CSV export tooling). Both omitted is the
     *       common case.</li>
     * </ul>
     *
     * <p>Response shape: {@code {"since": "ISO", "rows": [{"timestamp": "ISO",
     * "agentId": N, "channelType": "...", "usageJson": "{...}",
     * "modelProvider": "..."}, ...]}}.
     * {@code usageJson} is the original Message column verbatim so the
     * frontend's TS types ({@code MessageUsage}) deserialize without
     * conversion; carries every pricing/token field the cost helpers need.
     * A scheduled task run's replies (TaskRunMessage) come back too, with
     * {@code channelType} {@code task} (JF-150); {@code channelType=task}
     * returns only those. A {@code /btw} answer's usage comes back under its
     * conversation's agent and channel (JF-213).
     *
     * <p>Only rows with non-null {@code usageJson} are returned — user and
     * tool messages have no usage and would just be filtered out client-side
     * anyway.
     */
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = CostResponse.class)))
    @Operation(summary = "List per-turn and /btw side-answer cost rows since a timestamp for client-side aggregation; "
            + "an agent other than main reads only its own turns")
    @AgentAccess(OWN_ONLY)
    public static void cost() {
        var resetAt = costResetAt();
        var asked = parseSinceParam(params.get(KEY_SINCE));
        Instant since = resetAt != null && resetAt.isAfter(asked) ? resetAt : asked;
        Long agentId = RequestPrincipal.scopedAgentId(parseAgentIdParam(params.get("agentId")));
        var channelTypeParam = params.get("channelType");
        String channelType = (channelTypeParam != null && !channelTypeParam.isBlank())
                ? channelTypeParam : null;

        var timed = new ArrayList<TimedCostRow>();
        if (!TASK_CHANNEL.equals(channelType)) {
            timed.addAll(chatCostRows(since, agentId, channelType));
            timed.addAll(sideAnswerCostRows(since, agentId, channelType));
        }
        if (channelType == null || TASK_CHANNEL.equals(channelType)) timed.addAll(taskCostRows(since, agentId));
        // By instant, not by the ISO text: Instant.toString drops a zero fraction, so the text misorders one second.
        timed.sort(Comparator.comparing(TimedCostRow::at));
        var rows = timed.stream().map(TimedCostRow::row).toList();
        var subscriptions = RequestPrincipal.isOperatorOrMainAgent()
                ? SubscriptionValue.forFleet(resetAt, AppClock.now())
                : List.<SubscriptionValue.ProviderValue>of();

        renderJSON(GSON.toJson(new CostResponse(since.toString(), resetAt != null ? resetAt.toString() : null, rows,
                subscriptions)));
    }

    /**
     * DELETE /api/metrics/cost — start Chat Cost over from now. Its rows are the usage records on the replies themselves,
     * which compaction and routing read too, so the reset moves the point it counts from and deletes nothing.
     */
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = StatusResponse.class)))
    @Operation(summary = "Reset Chat Cost: count only usage recorded from now on; no usage record is deleted")
    @AgentAccess(value = OPERATOR_ONLY, reason = "moves the point the operator's cost figures count from")
    public static void resetCost() {
        ConfigService.set(COST_RESET_KEY, AppClock.now().toString());
        renderJSON(GSON.toJson(new StatusResponse(STATUS_RESET)));
    }

    /** The Chat Cost reset point; an unparsable value, which only a hand-written config row can hold, counts as none. */
    private static @Nullable Instant costResetAt() {
        var stored = ConfigService.get(COST_RESET_KEY);
        if (stored == null || stored.isBlank()) return null;
        try {
            return Instant.parse(stored);
        } catch (DateTimeParseException _) {
            return null;
        }
    }

    private static final String COST_RESET_KEY = "cost.metrics.resetAt";

    /** JF-150: the {@code channelType} a scheduled task run's cost rows carry. */
    private static final String TASK_CHANNEL = "task";

    private record TimedCostRow(Instant at, CostRow row) {}

    private static List<TimedCostRow> chatCostRows(Instant since, @Nullable Long agentId,
                                                   @Nullable String channelType) {
        // Build JPQL with positional params. Hibernate's optimizer collapses
        // the JOIN to the existing idx_message_conversation index plus the
        // conversation row lookup; for operator-scale traffic the planner is
        // fast enough that an explicit Message.created_at index isn't needed.
        //
        // JCLAW-280: project the conversation's effective model provider via
        // COALESCE(conversation.modelProviderOverride, agent.modelProvider).
        // The cost dashboard partitions rows into per-token vs subscription
        // subsections by reading each provider's modality from ProviderRegistry.
        var jpql = new StringBuilder(
                "SELECT m.createdAt, c.agent.id, c.channelType, m.usageJson, "
                        + "COALESCE(c.modelProviderOverride, c.agent.modelProvider) "
                        + "FROM Message m JOIN m.conversation c "
                        + "WHERE m.createdAt >= ?1 "
                        + "AND m.usageJson IS NOT NULL");
        int paramIdx = 2;
        Integer agentParamIdx = null;
        Integer channelParamIdx = null;
        if (agentId != null) {
            jpql.append(" AND c.agent.id = ?").append(paramIdx);
            agentParamIdx = paramIdx;
            paramIdx++;
        }
        if (channelType != null) {
            jpql.append(" AND c.channelType = ?").append(paramIdx);
            channelParamIdx = paramIdx;
            // paramIdx not incremented — no further branches consume it.
        }

        var query = JPA.em().createQuery(jpql.toString(), Object[].class);
        query.setParameter(1, since);
        if (agentParamIdx != null) query.setParameter(agentParamIdx, agentId);
        if (channelParamIdx != null) query.setParameter(channelParamIdx, channelType);

        var rows = new ArrayList<TimedCostRow>();
        for (var r : query.getResultList()) {
            var at = (Instant) r[0];
            rows.add(new TimedCostRow(at, new CostRow(at.toString(), (Long) r[1], (String) r[2], (String) r[3],
                    (String) r[4])));
        }
        return rows;
    }

    /**
     * JF-150: a task run's replies, attributed to the task's agent. The provider is the one the record names,
     * the model the fire really ran on, which a task's own model pin can make differ from the agent's.
     */
    @SuppressWarnings("java:S2077") // the JPQL is constant fragments; since and agentId are bound
    private static List<TimedCostRow> taskCostRows(Instant since, @Nullable Long agentId) {
        var jpql = "SELECT m.createdAt, t.agent.id, m.usageJson, t.agent.modelProvider "
                + "FROM TaskRunMessage m JOIN m.taskRun r JOIN r.task t "
                + "WHERE m.createdAt >= ?1 AND m.usageJson IS NOT NULL"
                + (agentId != null ? " AND t.agent.id = ?2" : "");
        var query = JPA.em().createQuery(jpql, Object[].class);
        query.setParameter(1, since);
        if (agentId != null) query.setParameter(2, agentId);

        var rows = new ArrayList<TimedCostRow>();
        for (var r : query.getResultList()) {
            var at = (Instant) r[0];
            var usageJson = (String) r[2];
            rows.add(new TimedCostRow(at, new CostRow(at.toString(), (Long) r[1], TASK_CHANNEL, usageJson,
                    recordedProvider(usageJson, (String) r[3]))));
        }
        return rows;
    }

    /**
     * JF-213: each {@code /btw} answer's usage, under its conversation's agent and channel. The provider is the one
     * the record names, the model that answered, which a failover can make differ from the conversation's.
     */
    @SuppressWarnings("java:S2077") // the JPQL is constant fragments; every value is bound
    private static List<TimedCostRow> sideAnswerCostRows(Instant since, @Nullable Long agentId,
                                                         @Nullable String channelType) {
        var query = JPA.em().createQuery("SELECT u.createdAt, c.agent.id, c.channelType, u.usageJson, "
                        + "COALESCE(c.modelProviderOverride, c.agent.modelProvider) "
                        + "FROM SideAnswerUsage u JOIN u.conversation c WHERE u.createdAt >= :since"
                        + (agentId != null ? " AND c.agent.id = :agentId" : "")
                        + (channelType != null ? " AND c.channelType = :channelType" : ""), Object[].class)
                .setParameter("since", since);
        if (agentId != null) query.setParameter("agentId", agentId);
        if (channelType != null) query.setParameter("channelType", channelType);
        var rows = new ArrayList<TimedCostRow>();
        for (var r : query.getResultList()) {
            var at = (Instant) r[0];
            var usageJson = (String) r[3];
            rows.add(new TimedCostRow(at, new CostRow(at.toString(), (Long) r[1], (String) r[2], usageJson,
                    recordedProvider(usageJson, (String) r[4]))));
        }
        return rows;
    }

    private static String recordedProvider(String usageJson, String otherwise) {
        var recorded = JsonParser.parseString(usageJson).getAsJsonObject().get("modelProvider");
        return recorded != null && recorded.isJsonPrimitive() ? recorded.getAsString() : otherwise;
    }

    /**
     * Parsed loadtest request — collapses the body-parsing branch tower into one record carrier. With
     * {@code compare}, {@code path} is {@code TURN}, and a {@code STREAM} run at the same settings goes before or
     * after it in {@link LoadTestRunner#nextCompareOrder}'s order.
     */
    private record LoadtestInput(int concurrency, int turns, int ttftMs, int tokensPerSecond,
                                 int responseTokens, int simulatedToolCalls, int toolSleepMs,
                                 boolean compress, @Nullable String provider, @Nullable String model,
                                 boolean real, boolean toolAgent, @Nullable String userMessage,
                                 List<String> prompts, @Nullable String agentName,
                                 LoadTestRunner.Path path, boolean compare) {

        LoadTestRunner.Request request(LoadTestRunner.Path on) {
            return new LoadTestRunner.Request(concurrency, turns, compress,
                    new LoadTestHarness.Scenario(ttftMs, tokensPerSecond, responseTokens, simulatedToolCalls, toolSleepMs),
                    real, toolAgent, provider, model, userMessage, prompts, agentName, on);
        }
    }

    /**
     * POST /api/metrics/loadtest — run a synchronous load test of chat turns,
     * against the in-process mock provider unless a provider and model are named.
     *
     * <p>Request body (all fields optional, shown with defaults):
     * <pre>{
     *   "concurrency": 10,
     *   "turns": 5,
     *   "ttftMs": 100,
     *   "tokensPerSecond": 50,
     *   "responseTokens": 40,
     *   "compress": false,
     *   "path": "turn"
     * }</pre>
     *
     * <p>{@code path} is how each turn is started and read ({@link LoadTestRunner.Path}): {@code turn}, as the chat
     * page does, through {@code POST /api/chat/turn} and a subscription to the conversation's stream; {@code stream},
     * through {@code POST /api/chat/stream}, with no subscriber; or {@code compare}, one run on each at the same
     * settings, each after its own warmup turn, answered with the {@code turn} run, the {@code stream} run as its
     * {@code baseline}, the {@code subscriberCost} between them, and the {@code compareOrder} they ran in, which
     * alternates from one compare to the next (JF-211).
     *
     * <p>{@code turns} is the number of sequential chat requests each worker
     * sends *within the same conversation*, which the run creates empty before
     * turn 1 and every turn names by its {@code conversationId}. This shape
     * exercises growing-history behavior (system-prompt
     * assembly cost, provider prompt-cache hits, model recall on repeated
     * questions) under load. To simulate N independent fresh-conversation
     * starts instead, set {@code turns=1} and crank {@code concurrency}.
     *
     * <p>{@code prompts} (optional) is an array of per-turn user messages.
     * When provided, turn t sends {@code prompts[t]} instead of replaying
     * {@code userMessage}; the array must contain at least {@code turns}
     * entries. Mutually exclusive with a non-blank {@code userMessage}. Use
     * to drive a varied question sequence inside a growing conversation —
     * separates "model recall on repeated questions" (single-message mode)
     * from "model behavior across a topic flow" (varied mode).
     *
     * <p>{@code compress=true} adds {@code Accept-Encoding: br, gzip} to each
     * harness request so the pipeline's {@link io.netty.handler.codec.http.HttpContentCompressor}
     * (when wired) actually engages on the response.
     *
     * <p>Returns the aggregate counts + wall-clock. Use GET
     * /api/metrics/latency afterwards for per-segment histograms.
     */
    @SuppressWarnings("java:S2259")
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = LoadtestResponse.class)))
    @AgentAccess(value = OPERATOR_ONLY, reason = "drives a synthetic load sweep -- resource and cost abuse")
    public static void loadtest() {
        var input = parseLoadtestInput();
        validateLoadtestInput(input);
        enableMockProviderIfNeeded(input.real());

        // Auto-bump the LLM dispatcher cap if --concurrency would saturate it.
        // The default 64-per-host (or auto-tuned 8*cores) is sized for steady
        // production traffic; loadtest at higher concurrency against one host
        // (mock or single real provider) would otherwise queue at the
        // dispatcher and inflate the ttft segment by the queue time. Snapshot
        // here, restore in finally so the cap returns to its operator-tuned
        // value after the test.
        int origPerHost = HttpFactories.llmDispatcherMaxRequestsPerHost();
        int origMax = HttpFactories.llmDispatcherMaxRequests();
        boolean dispatcherBumped = input.concurrency() > origPerHost;
        if (dispatcherBumped) {
            int newPerHost = input.concurrency() + 16;
            int newMax = Math.max(origMax, newPerHost * 2);
            HttpFactories.setLlmDispatcherCapTransient(newPerHost, newMax);
        }

        // A loadtest measures the chat turn. Recall embeds the user's message on every turn,
        // synchronously, before the chat call starts — and that embedding goes to a provider
        // with its own concurrency limit, so at scale the measurement describes that provider
        // rather than this one. Measured over 50-turn runs with cold caches: 107 ms/turn at
        // c=10 against 1115 ms at c=100, linear in offered load, while the JVM sat idle (four
        // lock-contention events, no CPU saturation). Disabled for the run and restored after;
        // recall still runs on its keyword leg, so the retrieval path stays exercised.
        //
        // An in-memory override, not a config write: ConfigService.set joins this request's
        // transaction, so persisting the flag held a write lock on CONFIG for the whole run and
        // the next config write in the process timed out against it. The store reads the value
        // once into a final field at construction, so the singleton is dropped on both edges.
        boolean vectorWasEnabled = MemoryVectorSettings.enabled();
        if (vectorWasEnabled) {
            MemoryVectorSettings.setTransientOverride(false);
            MemoryStoreFactory.reset();
        }

        try {
            var out = input.compare() ? runCompare(input) : runOne(input, input.path()).response();
            teardownLoadtest(input);
            renderJSON(GSON.toJson(out));
        } catch (Result r) {
            throw r;
        } catch (Exception e) {
            teardownLoadtest(input);
            ApiResponses.error(500, ApiResponses.INTERNAL_ERROR, "Load test failed: " + e.getMessage());
        } finally {
            if (dispatcherBumped) {
                HttpFactories.setLlmDispatcherCapTransient(origPerHost, origMax);
            }
            if (vectorWasEnabled) {
                MemoryVectorSettings.setTransientOverride(null);
                MemoryStoreFactory.reset();
            }
        }
    }

    private record LoadtestRun(LoadTestRunner.Result result, JsonObject response) {}

    private static LoadtestRun runOne(LoadtestInput input, LoadTestRunner.Path path) throws Exception {
        long toolsBefore = LoadTestSleepTool.invocations();
        var result = LoadTestRunner.run(input.request(path));
        return new LoadtestRun(result, buildLoadtestResponse(result, input, LoadTestSleepTool.invocations() - toolsBefore));
    }

    /** {@code compare}: one run on each path, in {@link LoadTestRunner#nextCompareOrder}'s order. */
    private static JsonObject runCompare(LoadtestInput input) throws Exception {
        var order = LoadTestRunner.nextCompareOrder();
        var runs = new EnumMap<LoadTestRunner.Path, LoadtestRun>(LoadTestRunner.Path.class);
        for (var path : order) {
            // The second run starts from the database the first one did.
            if (!runs.isEmpty()) LoadTestRunner.cleanupConversations();
            runs.put(path, runOne(input, path));
        }
        var withSubscriber = Objects.requireNonNull(runs.get(LoadTestRunner.Path.TURN));
        var withoutSubscriber = Objects.requireNonNull(runs.get(LoadTestRunner.Path.STREAM));
        var out = withSubscriber.response();
        out.add("baseline", withoutSubscriber.response());
        out.add("subscriberCost", GSON.toJsonTree(
                LoadTestRunner.subscriberCost(withoutSubscriber.result(), withSubscriber.result())));
        out.add("compareOrder", GSON.toJsonTree(order.stream().map(ApiMetricsController::pathName).toList()));
        return out;
    }

    private static String pathName(LoadTestRunner.Path path) {
        return path.name().toLowerCase(Locale.ROOT);
    }

    /**
     * Undo per-run registration after a loadtest: stop the mock harness (mock
     * runs) or unregister {@code loadtest_sleep} (tools runs). A real non-tool
     * run leaves nothing to undo.
     */
    private static void teardownLoadtest(LoadtestInput input) {
        if (!input.real()) {
            LoadTestHarness.stop();
            LoadTestRunner.disable();
        } else if (input.toolAgent()) {
            LoadTestRunner.disable();  // flips loadtest-mock.enabled=false → unregisters the tool
        }
        // A run leaves conversations, messages, event rows and latency samples behind, and
        // until JCLAW-942 that sweep only happened when someone passed --clean. The samples
        // are the reason it now runs every time: they feed the Chat Performance dashboard,
        // which is meant to describe the operator's own agents, and one c=100 run wrote
        // 60,436 of them against 146 from real chat. Safe here — the run's token and cost
        // aggregation reads those messages before this point.
        LoadTestRunner.cleanupConversations();
    }

    @SuppressWarnings("java:S2259")
    private static LoadtestInput parseLoadtestInput() {
        var body = JsonBodyReader.readJsonBody();
        int concurrency = readInt(body, "concurrency", 10);
        int turns = readInt(body, "turns", 5);
        int ttftMs = readInt(body, "ttftMs", 100);
        int tokensPerSecond = readInt(body, "tokensPerSecond", 50);
        int responseTokens = readInt(body, "responseTokens", 40);
        int simulatedToolCalls = readInt(body, "simulatedToolCalls", 0);
        int toolSleepMs = readInt(body, "toolSleepMs", 200);
        boolean compress = readBool(body, "compress", false);

        // Real-provider mode is implied by both `provider` and `model` being
        // set (non-blank). Operators don't pass a separate `real` flag — its
        // joint presence is the signal. Mismatched half-set state is rejected
        // below so callers can't accidentally fall through to mock mode by
        // forgetting one of the two fields.
        String provider = readString(body, "provider", null);
        String model = readString(body, "model", null);
        boolean providerSet = provider != null && !provider.isBlank();
        boolean modelSet = model != null && !model.isBlank();
        if (providerSet != modelSet) {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST, "provider and model must be set together (or both omitted for mock mode)");
        }
        boolean real = providerSet;  // both set ⇔ real-provider run
        // The single-tool benchmark twin (__loadtest_tools__): exposes
        // loadtest_sleep to a real model. Requires real mode — a real model
        // must decide to call the tool (there is no forced tool_choice).
        boolean toolAgent = readBool(body, "toolAgent", false);
        if (toolAgent && !real) {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST,
                    "toolAgent requires a real provider (set provider and model)");
        }
        // Optional per-run user message override. Default lives in
        // LoadTestRunner so the constant has one home.
        String userMessage = readString(body, "userMessage", null);
        var prompts = parsePromptsField(body, userMessage);

        // Drive an existing agent instead of a benchmark twin, so the run ships
        // a real tool array. Both twins pin their tool surface by name, which is
        // right for model-speed benchmarks and useless for measuring anything
        // about the tools array itself (JCLAW-840).
        String pathName = readString(body, "path", "turn");
        boolean compare = "compare".equals(pathName);
        LoadTestRunner.Path path = switch (pathName == null ? "" : pathName) {
            case "turn", "compare" -> LoadTestRunner.Path.TURN;
            case "stream" -> LoadTestRunner.Path.STREAM;
            default -> {
                ApiResponses.error(400, ApiResponses.INVALID_REQUEST, "path must be turn, stream or compare");
                throw ApiResponses.unreachable();
            }
        };

        String agentName = readString(body, "agentName", null);
        if (agentName != null && !agentName.isBlank() && !real) {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST,
                    "agentName requires a real provider (set provider and model)");
        }
        if (agentName != null && !agentName.isBlank() && toolAgent) {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST,
                    "agentName and toolAgent are mutually exclusive");
        }

        return new LoadtestInput(concurrency, turns, ttftMs, tokensPerSecond, responseTokens,
                simulatedToolCalls, toolSleepMs, compress, provider, model, real, toolAgent, userMessage, prompts,
                agentName, path, compare);
    }

    /**
     * Optional varied-prompts mode: an array of per-turn user messages.
     * When present, turn t sends prompts[t] instead of replaying
     * userMessage. Mutually exclusive with a non-blank userMessage so the
     * wire format never carries two conflicting per-turn message
     * strategies.
     */
    @SuppressWarnings("java:S2259")
    private static List<String> parsePromptsField(@Nullable JsonObject body, @Nullable String userMessage) {
        // LoadTestRunner treats null and empty identically (`!= null && !isEmpty()` guard
        // at the consumer); returning an empty list rather than null keeps the contract
        // predictable for any caller that doesn't replicate that guard.
        if (body == null || !body.has(KEY_PROMPTS) || body.get(KEY_PROMPTS).isJsonNull()) return List.of();
        List<String> prompts;
        try {
            var arr = body.getAsJsonArray(KEY_PROMPTS);
            prompts = new ArrayList<>(arr.size());
            for (var el : arr) prompts.add(el.getAsString());
        } catch (Exception _) {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST, "Invalid 'prompts' — must be an array of strings");
            return List.of(); // unreachable — error() throws
        }
        if (userMessage != null && !userMessage.isBlank()) {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST, "userMessage and prompts are mutually exclusive");
        }
        return prompts;
    }

    @SuppressWarnings("java:S2259")
    private static void validateLoadtestInput(LoadtestInput input) {
        int maxConcurrency = ConfigService.getInt("provider.loadtest-mock.maxConcurrency", 100);
        int maxTurns = ConfigService.getInt("provider.loadtest-mock.maxTurns", 50);
        if (input.concurrency() < 1 || input.concurrency() > maxConcurrency) {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST, "concurrency must be between 1 and " + maxConcurrency);
        }
        if (input.turns() < 1 || input.turns() > maxTurns) {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST, "turns must be between 1 and " + maxTurns);
        }
        // Empty means "no varied-prompts mode" (parsePromptsField normalizes an
        // absent field to List.of(), not null) — only a non-empty array must
        // cover every turn. Checking size on the empty default rejected every
        // promptless run with a bogus 400 (regression from the S2259 cleanup).
        if (input.prompts() != null && !input.prompts().isEmpty()
                && input.prompts().size() < input.turns()) {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST, "prompts array has " + input.prompts().size() + " entries but turns=" + input.turns()
                    + "; provide at least one prompt per turn");
        }
    }

    /**
     * Enable the mock provider in its own transaction so it's committed
     * before the loadtest requests fire (they use separate connections).
     * Skip in real-provider mode — that path uses an existing registered
     * provider seeded by DefaultConfigJob or the operator at boot.
     */
    @SuppressWarnings("java:S2259")
    private static void enableMockProviderIfNeeded(boolean real) {
        if (real) return;
        try {
            Tx.inOwnTransaction(() -> {
                ConfigService.setWithSideEffects("provider.loadtest-mock.enabled", "true");
            });
        } catch (RuntimeException e) {
            ApiResponses.error(500, ApiResponses.INTERNAL_ERROR, "Failed to enable mock provider: " + e.getMessage());
        }
    }

    private static JsonObject buildLoadtestResponse(LoadTestRunner.Result result, LoadtestInput input,
                                                    long toolInvocations) {
        var out = new JsonObject();
        out.addProperty("path", pathName(result.path()));
        out.addProperty("totalRequests", result.totalRequests());
        out.addProperty("successCount", result.successCount());
        out.addProperty("errorCount", result.errorCount());
        out.addProperty("queuedCount", result.queuedCount());
        out.addProperty("wallClockMs", result.wallClockMs());
        out.addProperty("avgPerRequestMs", result.avgPerRequestMs());
        out.addProperty("minPerRequestMs", result.minPerRequestMs());
        out.addProperty("maxPerRequestMs", result.maxPerRequestMs());
        // Per-run averages — useful in both modes. For mock runs they
        // confirm the harness honored the requested scenario; for real-
        // provider runs they're the only reliable view of provider
        // performance (the mock-shape ttftMs / tokensPerSecond inputs are
        // ignored by the runner once it routes to a real provider).
        out.addProperty("avgTtftMs", result.avgTtftMs());
        // Measured by the clients over their successful turns, from each start's send to its complete frame on either
        // path, so a run on each compares like for like.
        out.addProperty("clientTtftMeanMs", result.clientTtftMeanMs());
        out.addProperty("clientDurationMeanMs", result.clientDurationMeanMs());
        out.addProperty("avgResponseTokens", result.avgResponseTokens());
        // Reasoning tokens are surfaced separately so cross-model
        // comparisons see the full picture: a "70 visible / 3000 reasoning"
        // model is doing very different work from a "70 visible / 0
        // reasoning" model even when their visible-token rates match.
        out.addProperty("avgReasoningTokens", result.avgReasoningTokens());
        // What the run cost, while the rows it is computed from still exist — teardown
        // deletes them, which is why this never reached the Chat Cost dashboard (JCLAW-942).
        // costUsd is the provider's own figure summed across turns; 0 when the provider
        // reported none (every mock run, and providers that do not price per call).
        out.addProperty("promptTokens", result.promptTokens());
        out.addProperty("completionTokens", result.completionTokens());
        out.addProperty("costUsd", result.costUsd());
        out.addProperty("avgTokensPerSec", round1(result.avgTokensPerSec()));
        // Provider/model are echoed only in real-provider mode. Their
        // presence (vs absence) IS the run-mode signal — no separate
        // `realProvider` field needed.
        if (input.real()) {
            out.addProperty("provider", input.provider());
            out.addProperty("model", input.model());
        }
        // Tools benchmark: how often the real model actually invoked
        // loadtest_sleep. No forced tool_choice, so the call is prompt-driven —
        // toolCallsPerTurn near 1.0 means the model complied on (nearly) every
        // turn; a low value means the metric is diluted by no-tool turns.
        if (input.toolAgent()) {
            out.addProperty("toolInvocations", toolInvocations);
            long expectedTurns = (long) input.turns() * input.concurrency();
            out.addProperty("toolCallsPerTurn",
                    expectedTurns == 0 ? 0.0 : round1((double) toolInvocations / expectedTurns));
        }
        // Per-turn breakdown only when turns > 1 (LoadTestRunner returns
        // null otherwise). Renders as an array of {turn, count, ttftMeanMs,
        // ttftP50Ms, ...} objects, ordered by turn position.
        if (result.turnBuckets() != null) {
            out.add("turnBuckets", GSON.toJsonTree(result.turnBuckets()));
        }
        // Server-side segment breakdown for this run only — see
        // LoadTestRunner.SegmentBreakdown. Always present (single-turn
        // runs still benefit from the segment view).
        if (result.serverSegments() != null && !result.serverSegments().isEmpty()) {
            out.add("serverSegments", GSON.toJsonTree(result.serverSegments()));
        }
        return out;
    }

    /** DELETE /api/metrics/loadtest — stop the embedded mock provider. */
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = StatusResponse.class)))
    @AgentAccess(value = OPERATOR_ONLY, reason = "stops the operator's load-test harness mid-run")
    public static void stopLoadtest() {
        LoadTestHarness.stop();
        renderJSON(GSON.toJson(new StatusResponse("stopped")));
    }

    /** DELETE /api/metrics/loadtest/data — delete loadtest conversations, messages, and events. */
    @SuppressWarnings("java:S2259")
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = StatusResponse.class)))
    @AgentAccess(value = OPERATOR_ONLY, reason = "bulk-deletes the conversations a load test left behind")
    public static void cleanLoadtest() {
        LoadTestRunner.cleanupConversations();
        LoadTestRunner.forgetMockBreaker();
        renderJSON(GSON.toJson(new StatusResponse("cleaned")));
    }

    @SuppressWarnings("java:S2259")
    private static int readInt(@Nullable JsonObject body, String key, int defaultValue) {
        if (body == null || !body.has(key) || body.get(key).isJsonNull()) return defaultValue;
        try {
            return body.get(key).getAsInt();
        } catch (Exception _) {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST, "Invalid integer for '" + key + "'");
            return defaultValue; // unreachable
        }
    }

    @SuppressWarnings("java:S2259")
    private static boolean readBool(@Nullable JsonObject body, String key, boolean defaultValue) {
        if (body == null || !body.has(key) || body.get(key).isJsonNull()) return defaultValue;
        try {
            return body.get(key).getAsBoolean();
        } catch (Exception _) {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST, "Invalid boolean for '" + key + "'");
            return defaultValue; // unreachable
        }
    }

    @SuppressWarnings("java:S2259")
    private static @Nullable String readString(@Nullable JsonObject body, String key, @Nullable String defaultValue) {
        if (body == null || !body.has(key) || body.get(key).isJsonNull()) return defaultValue;
        try {
            return body.get(key).getAsString();
        } catch (Exception _) {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST, "Invalid string for '" + key + "'");
            return defaultValue; // unreachable
        }
    }

    /** Round to one decimal so tokens-per-second prints as 47.3 instead of 47.27272727. */
    private static double round1(double v) {
        return Math.round(v * 10.0) / 10.0;
    }

    @SuppressWarnings("java:S2259")
    private static Instant parseSinceParam(@Nullable String sinceParam) {
        if (sinceParam == null || sinceParam.isBlank()) {
            return AppClock.now().minus(30, ChronoUnit.DAYS);
        }
        try {
            return Instant.parse(sinceParam);
        } catch (DateTimeParseException _) {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST, "Invalid 'since' — must be ISO-8601 instant (e.g. 2026-04-10T00:00:00Z)");
            throw ApiResponses.unreachable();
        }
    }

    @SuppressWarnings("java:S2259")
    private static @Nullable Long parseAgentIdParam(@Nullable String agentIdParam) {
        if (agentIdParam == null || agentIdParam.isBlank()) return null;
        try {
            return Long.parseLong(agentIdParam);
        } catch (NumberFormatException _) {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST, "Invalid 'agentId' — must be numeric");
            throw ApiResponses.unreachable();
        }
    }
}
