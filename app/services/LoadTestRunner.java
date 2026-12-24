package services;

import com.google.errorprone.annotations.MustBeClosed;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import llm.LlmResilience;
import llm.ProviderRegistry;
import models.Agent;
import models.ChannelType;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.RequestBody;
import okhttp3.ResponseBody;
import org.jspecify.annotations.Nullable;
import play.Logger;
import play.Play;
import play.db.jpa.JPA;
import play.libs.Crypto;
import play.libs.Time;
import play.mvc.CookieDataCodec;
import play.mvc.Scope;
import services.search.LuceneIndexer;
import utils.AppClock;
import utils.CircuitBreakers;
import utils.HttpFactories;
import utils.HttpKeys;
import utils.LatencyStats;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.IntFunction;

/**
 * Drives concurrent chat turns over HTTP for load testing, by default as the chat page sends and reads them
 * ({@link Path#TURN}). Exercises the full pipeline (Netty → Invoker pool → controller → AgentRunner →
 * provider HTTP client → frames to the client → persist) so the LatencyTrace histograms
 * populate with realistic numbers, including {@code queue_wait}.
 *
 * <p>Uses a local {@link LoadTestHarness} mock provider unless
 * {@code realProvider} is set. Auth-gated at the controller layer.
 */
public final class LoadTestRunner {

    private static final String PARAM_AGENT = "agent";
    private static final String FIELD_CONVERSATION_ID = "conversationId";
    private static final String PROVIDER_PREFIX = "provider.";

    /**
     * Reserved agent name. The API layer hides this agent from every list and
     * by-id endpoint and rejects user attempts to create or rename to this
     * name — the load-test harness is the only legitimate writer, and it goes
     * through direct JPA here, bypassing the API.
     */
    public static final String LOADTEST_AGENT_NAME = "__loadtest__";
    /**
     * Reserved agent name for the single-tool benchmark twin. Gets the same
     * hide/reject treatment as {@link #LOADTEST_AGENT_NAME}, but is exempt from
     * the zero-tools gate in {@link agents.ToolRegistry} so it exposes exactly
     * {@code loadtest_sleep} — a real provider then drives one deterministic
     * tool round, letting us baseline the tool path with real LLM latency.
     */
    public static final String LOADTEST_TOOLS_AGENT_NAME = "__loadtest_tools__";
    /**
     * Reserved provider name. Config keys under {@code provider.loadtest-mock.*}
     * are filtered out of the public {@code /api/config} endpoints for the
     * same reason — the harness drives this provider via {@code ConfigService}
     * directly, which bypasses the filter.
     */
    public static final String LOADTEST_PROVIDER = "loadtest-mock";
    private static final String LOADTEST_MODEL = "mock-model";
    /** The username {@link #mintAdminSessionCookie} signs in as, which a web turn takes as its conversation's peer. */
    private static final String LOADTEST_USERNAME = "admin";
    private static final MediaType JSON_MEDIA_TYPE = MediaType.get(HttpKeys.APPLICATION_JSON);
    private static final String STREAM_TURN = "POST /api/chat/stream";
    private static final Duration TURN_TIMEOUT = Duration.ofSeconds(120);
    private static final Duration WARMUP_TIMEOUT = Duration.ofSeconds(60);
    private static final String WARMUP_TURN = "the warmup turn";
    /** Recorded by every trace that got past its prologue, at its end: one per streamed turn. */
    private static final String TRACE_ENDED = "prologue";
    /**
     * A turn's trace ends just after its terminal frame goes out, so this is only how long a run waits for a turn that
     * left no trace.
     */
    private static final Duration TRACE_END_WAIT = Duration.ofSeconds(1);

    /**
     * Default real-provider name when {@link Request#realProvider} is true and
     * {@link Request#provider} is null/blank. Routes through
     * {@link llm.OllamaProvider} via the substring match in
     * {@link llm.LlmProvider#forConfig}; the provider config is seeded by
     * {@link jobs.DefaultConfigJob} at boot.
     */
    public static final String DEFAULT_REAL_PROVIDER = "ollama-local";

    /**
     * Default user message when {@link Request#userMessage} is not provided.
     * Length-constrained, factual, and well-known across every model so
     * cross-provider tokens-per-second comparisons measure speed instead of
     * "model A volunteered 500 tokens, model B volunteered 50 tokens".
     */
    public static final String DEFAULT_USER_MESSAGE =
            "Why is the sky blue? Answer in exactly 50 words.";

    /**
     * Default message for the tools benchmark ({@link #LOADTEST_TOOLS_AGENT_NAME}).
     * Explicit and imperative because there is no forced tool_choice — the model
     * must be prompted into calling {@code loadtest_sleep}, and the run reports
     * how often it actually did (the tool-call rate).
     */
    public static final String DEFAULT_TOOL_USER_MESSAGE =
            "Call the loadtest_sleep tool with ms=200 to pause, then reply with only: done";

    /**
     * How a simulated client runs a turn. {@code TURN} is the chat page's way (JF-202): {@code POST /api/chat/turn},
     * read from the client's subscription to its conversation's stream. {@code STREAM} is {@code POST /api/chat/stream},
     * whose own response carries the turn's frames with no subscriber attached: the baseline a {@code TURN} run is
     * compared with to see what delivering frames to a subscriber costs (JF-211).
     */
    public enum Path { TURN, STREAM }

    /**
     * Loadtest run shape.
     *
     * @param concurrency  number of parallel virtual workers
     * @param turns        number of turns each worker runs in its
     *                     conversation
     * @param compress     when true, requests carry
     *                     {@code Accept-Encoding: br, gzip}
     * @param scenario     mock-endpoint timing scenario (ignored when
     *                     {@code realProvider} is true)
     * @param realProvider when true, the run hits the configured real
     *                     provider instead of the mock harness
     * @param provider     real-provider name override (only meaningful when
     *                     {@code realProvider} is true)
     * @param model        real-provider model id override
     * @param userMessage  single message replayed every turn — useful for
     *                     measuring in-context recall and provider
     *                     prompt-cache hits on a stable prefix
     * @param prompts      when non-null and non-empty, OVERRIDES
     *                     {@code userMessage}: each turn {@code t} sends
     *                     {@code prompts.get(t)}, exercising the model with
     *                     a varied question sequence inside the same growing
     *                     conversation. Must contain at least {@link #turns()}
     *                     entries; the controller validates this before
     *                     dispatch. Mutually exclusive with
     *                     {@code userMessage} on the wire.
     * @param agentName    when set, drive an EXISTING agent by name instead of
     *                     the synthetic benchmark agents. Both benchmark agents
     *                     pin their tool surface by name in
     *                     {@link agents.ToolRegistry#getToolDefsForAgent} — zero tools
     *                     for {@code __loadtest__}, one for
     *                     {@code __loadtest_tools__} — which is correct for
     *                     measuring model speed but makes them useless for any
     *                     question ABOUT the tool array. A named agent takes no
     *                     short-circuit and ships its real tool set (JCLAW-840).
     *                     Requires {@code realProvider}. The named agent's
     *                     provider and model are overridden for the run and
     *                     restored afterwards, so point it at a disposable
     *                     agent rather than one serving live traffic.
     * @param path         how each turn is started and read
     */
    public record Request(int concurrency, int turns, boolean compress,
                          LoadTestHarness.Scenario scenario,
                          boolean realProvider, boolean toolAgent,
                          @Nullable String provider, @Nullable String model,
                          @Nullable String userMessage,
                          List<String> prompts,
                          @Nullable String agentName,
                          Path path) {

        /** True when this run drives an existing agent rather than a benchmark twin. */
        public boolean hasNamedAgent() {
            return agentName != null && !agentName.isBlank();
        }
    }

    /**
     * Agent binding for one run, plus what {@link #restoreNamedAgent} needs to
     * undo it. Carried as a value rather than a process-global static, so each
     * run undoes only its own binding.
     */
    public record AgentSetup(long agentId, @Nullable String namedAgent,
                             @Nullable String savedProvider, @Nullable String savedModel) {}

    /**
     * Aggregated outcome of a single load-test run, returned to the API caller.
     *
     * @param totalRequests      Total requests issued in the run (sum across
     *                           all workers and turns).
     * @param successCount       Requests that produced a complete response
     *                           without error.
     * @param errorCount         Requests that errored or timed out.
     * @param wallClockMs        End-to-end wall-clock duration of the run
     *                           in ms.
     * @param avgPerRequestMs    Mean per-request duration in ms.
     * @param minPerRequestMs    Fastest per-request duration in ms.
     * @param maxPerRequestMs    Slowest per-request duration in ms.
     * @param avgTtftMs          Mean time-to-first-token across this run's requests, in ms.
     *                           Computed from the {@code web} channel {@code ttft}
     *                           histogram delta. For reasoning models, TTFT includes
     *                           the time the model spent thinking before emitting
     *                           the first visible token. Unlike {@code clientTtftMeanMs},
     *                           it counts a queued turn, timed from the end of its own
     *                           prologue, so its wait in line is not in it; queued turns
     *                           added no {@code ttft} before JF-679, so a run with any does
     *                           not compare with an earlier one on this figure or on the
     *                           {@code ttft}, {@code stream_body} and {@code persist}
     *                           segments.
     * @param clientTtftMeanMs   Mean client-measured TTFT, in ms, over the successful turns that
     *                           started at once and showed a {@code token} frame.
     * @param clientDurationMeanMs Mean client-measured duration of the successful turns, in ms, from
     *                           each start's send to its {@code complete} frame on either path.
     * @param path               How the run's turns were started and read.
     * @param queuedCount        Turns whose start was answered {@code queued}: each ran when it drained,
     *                           with no reader attached, and is timed from a start that waited in line,
     *                           so a run with any is not measuring the chat page's turn alone. Their
     *                           durations count, and so do their server-side TTFTs and segments;
     *                           only the client TTFT leaves them out.
     * @param avgResponseTokens  Mean visible response tokens (provider-reported
     *                           {@code completion} minus {@code reasoning}) per
     *                           assistant message persisted by the loadtest
     *                           agent. 0 when no usage data was found.
     * @param avgReasoningTokens Mean internal reasoning tokens — visible
     *                           separately so reasoning-model overhead doesn't
     *                           silently inflate the visible-token count.
     *                           0 for non-reasoning models.
     * @param avgTokensPerSec    Per-request mean of
     *                           {@code visibleTokens / streamBodyMs * 1000} —
     *                           visible-content emission rate while streaming.
     *                           0 when stream timing data is unavailable.
     * @param turnBuckets        Per-turn-position breakdown of TTFT and
     *                           duration distributions. {@code null} when
     *                           {@code turns == 1} (nothing to distribute).
     *                           Reveals provider prompt-cache cliffs, growing-
     *                           history TTFT creep, and per-turn variance that
     *                           a flat aggregate hides.
     * @param serverSegments     Server-side {@link utils.LatencyTrace} segment
     *                           means for the just-completed run only (snapshot
     *                           delta from before workers fire to after they
     *                           complete). Splits client-measured turn duration
     *                           into where it was actually spent inside JClaw —
     *                           {@code prologue_conv} (DB conversation create/
     *                           lookup), {@code prologue_prompt} (system-prompt
     *                           assembly), {@code ttft} (provider-side wait),
     *                           {@code stream_body} (token generation), etc.
     *                           Combined with {@code turnBuckets}, lets you
     *                           attribute the cold-start cliff to the dominant
     *                           server-side segment.
     * @param firstFailure       Why the run's first failed turn failed, the warmup's included: the
     *                           provider and what it answered ({@code p failed: HTTP 500: ...}), or
     *                           the request and its answer, such as
     *                           {@code GET /api/conversations/12/queue answered 401 password_unset};
     *                           null when none failed (JF-1397). A turn that ended on an open breaker's
     *                           refusal gives way to a later one that ended on the provider's own
     *                           answer, since the refusal only repeats what earlier failures caused
     *                           (JF-1450).
     * @param firstFailureIn     Which turn {@code firstFailure} is from: {@code the warmup turn} or
     *                           {@code measured turn <n>}, counting each worker's turns from 1; null
     *                           when none failed.
     * @param breakerRefusedCount Measured turns that ended on a refusal by the provider's open circuit
     *                           breaker rather than on the provider's own answer.
     */
    public record Result(
            Path path,
            int totalRequests,
            int successCount,
            int errorCount,
            int queuedCount,
            long wallClockMs,
            long avgPerRequestMs,
            long minPerRequestMs,
            long maxPerRequestMs,
            long avgTtftMs,
            long clientTtftMeanMs,
            long clientDurationMeanMs,
            long avgResponseTokens,
            long avgReasoningTokens,
            double avgTokensPerSec,
            long promptTokens,
            long completionTokens,
            double costUsd,
            @Nullable List<TurnBucket> turnBuckets,
            List<SegmentBreakdown> serverSegments,
            @Nullable String firstFailure,
            @Nullable String firstFailureIn,
            int breakerRefusedCount) {}

    /**
     * Per-turn-position aggregate across all workers in a run. TTFT is
     * client-measured (request-send → first {@code type:"token"} SSE frame),
     * so it includes loopback round-trip — close to but not identical to the
     * server-side {@code web/ttft} histogram.
     *
     * @param turn           turn position (1-indexed)
     * @param count          successful turns at this position (excludes
     *                       errors / timeouts)
     * @param ttftCount      those of them that started at once and showed a {@code token} frame: a turn that
     *                       queued streams its tokens when it drains, but its first is timed from a start that
     *                       waited in line
     * @param ttftMeanMs     mean TTFT in ms across the {@code ttftCount} turns
     * @param ttftP50Ms      median TTFT in ms
     * @param ttftP95Ms      95th-percentile TTFT in ms
     * @param durationMeanMs mean total turn duration in ms
     * @param durationP50Ms  median total turn duration in ms
     * @param durationP95Ms  95th-percentile total turn duration in ms
     */
    public record TurnBucket(int turn, int count, int ttftCount,
                             long ttftMeanMs, long ttftP50Ms, long ttftP95Ms,
                             long durationMeanMs, long durationP50Ms, long durationP95Ms) {}

    /**
     * Per-segment server-side latency for one loadtest run. Percentiles
     * aren't included because deltas of HdrHistograms are not directly
     * subtractable; mean is sufficient for dominant-segment diagnosis.
     *
     * @param segment segment name (e.g. {@code "queue_wait"},
     *                {@code "prologue_conv"}, {@code "ttft"},
     *                {@code "stream_body"})
     * @param count   number of recordings in the segment's histogram during
     *                this run (post-warmup → post-workers)
     * @param sumMs   total ms accumulated across the {@code count} recordings
     * @param meanMs  {@code sumMs / count}, or {@code 0} when
     *                {@code count == 0}
     */
    public record SegmentBreakdown(String segment, long count, long sumMs, long meanMs) {}

    /**
     * One measure of what delivering a turn's frames to a conversation-stream subscriber costs (JF-211): its mean in a
     * {@link Path#STREAM} run, which has no subscriber, and in a {@link Path#TURN} run at the same settings.
     *
     * @param measure             {@code client.ttft} or {@code client.duration}, the clients' own timings, or
     *                            {@code server.<segment>} for a server-side segment either run recorded
     * @param withoutSubscriberMs the {@code STREAM} run's mean
     * @param withSubscriberMs    the {@code TURN} run's mean
     * @param costMs              {@code withSubscriberMs - withoutSubscriberMs}
     */
    public record SubscriberCost(String measure, long withoutSubscriberMs, long withSubscriberMs, long costMs) {}

    /** The cost of a subscriber, measure by measure, from one run on each {@link Path} at the same settings. */
    public static List<SubscriberCost> subscriberCost(Result withoutSubscriber, Result withSubscriber) {
        var costs = new ArrayList<SubscriberCost>();
        costs.add(cost("client.ttft", withoutSubscriber.clientTtftMeanMs(), withSubscriber.clientTtftMeanMs()));
        costs.add(cost("client.duration", withoutSubscriber.clientDurationMeanMs(),
                withSubscriber.clientDurationMeanMs()));
        var with = new LinkedHashMap<String, SegmentBreakdown>();
        for (var segment : withSubscriber.serverSegments()) with.put(segment.segment(), segment);
        for (var without : withoutSubscriber.serverSegments()) {
            var other = with.get(without.segment());
            if (without.count() == 0 && (other == null || other.count() == 0)) continue;
            costs.add(cost("server." + without.segment(), without.meanMs(), other == null ? 0 : other.meanMs()));
        }
        return costs;
    }

    private static SubscriberCost cost(String measure, long withoutSubscriberMs, long withSubscriberMs) {
        return new SubscriberCost(measure, withoutSubscriberMs, withSubscriberMs, withSubscriberMs - withoutSubscriberMs);
    }

    private static final AtomicInteger COMPARES = new AtomicInteger();

    /**
     * The order a compare runs its two paths in, the other one each time: the second run inherits the first one's JIT,
     * caches and connection pool, so a pair of compares puts each path in both places and that advantage cancels out.
     */
    public static List<Path> nextCompareOrder() {
        return COMPARES.getAndIncrement() % 2 == 0 ? List.of(Path.STREAM, Path.TURN) : List.of(Path.TURN, Path.STREAM);
    }

    /**
     * Server-side trace segments captured for the loadtest result. Subset
     * chosen for cold-start diagnosis: queue_wait reveals JClaw-internal
     * queueing before AgentRunner; prologue_* split server-side prep into
     * parse → conversation resolve/create → prompt assembly → tool config;
     * ttft isolates the wait for the provider's first byte; stream_body and
     * persist cover the streaming and post-stream paths.
     */
    private static final String[] TRACKED_SEGMENTS = {
            "queue_wait",
            "prologue", "prologue_parse", "prologue_conv",
            "prologue_prompt", "prologue_tools",
            // Decompose prologue_prompt, so they do not sum with the chain above; a router A/B reads them (JF-364).
            "prologue_assemble", "prologue_rewrite", "prologue_embed_query", "prologue_route",
            "dispatcher_wait", "tool_call_tail", "route_speculation_hit", "route_speculation_miss",
            "ttft", "stream_body", "persist", "terminal_tail"
    };

    private LoadTestRunner() {}

    public static Result run(Request req) throws Exception {
        if (req.concurrency() < 1 || req.turns() < 1) {
            throw new IllegalArgumentException("concurrency and turns must be ≥ 1");
        }

        var setup = setupLoadtestAgent(req);
        try {
            return runBound(req, setup.agentId());
        } finally {
            // A named agent is configuration the operator owns; hand it back
            // even when the run throws (JCLAW-840).
            restoreNamedAgent(setup);
        }
    }

    private static Result runBound(Request req, long agentId) throws Exception {
        var sessionCookie = mintAdminSessionCookie();
        var baseUrl = "http://127.0.0.1:" + Play.configuration.getProperty("http.port", "9000");

        // prompts (when present) overrides userMessage: turn t sends prompts.get(t); otherwise
        // the single prompt is replayed every turn. JsonObject.addProperty handles escaping on
        // both paths so quotes, backslashes and non-ASCII reach the wire unchanged.
        var messageFor = resolveMessageStrategy(req);

        // Same OkHttp tuning as the production LLM stack (virtual-thread dispatcher, 64-slot
        // ConnectionPool) so workers exercise the connection-pooling and threading model real
        // chat traffic does. Each call sets its own timeout.
        var client = HttpFactories.llmSingleShot();

        var deadlines = new ScheduledThreadPoolExecutor(1,
                Thread.ofPlatform().daemon().name("loadtest-deadline").factory());
        deadlines.setRemoveOnCancelPolicy(true);
        try {
            var metrics = new RunMetrics(req.concurrency(), req.turns());
            var ctx = new WorkerCtx(req, baseUrl, sessionCookie, agentId, messageFor, client, metrics, deadlines);
            var conversationIds = createConversations(agentId, req.concurrency());
            for (long id : conversationIds) LoadTestFailures.watch(id);
            try {
                return measure(ctx, conversationIds);
            } finally {
                for (long id : conversationIds) LoadTestFailures.unwatch(id);
            }
        } finally {
            deadlines.shutdownNow();
        }
    }

    private static Result measure(WorkerCtx ctx, long[] conversationIds) throws InterruptedException {
        var req = ctx.req();
        var metrics = ctx.metrics();
        runWarmup(ctx);

        var segmentsBefore = snapshotTrackedSegments();
        long tracesEndedBefore = readSegmentSnapshot("web", TRACE_ENDED)[0];
        long persistMarker = AppClock.now().toEpochMilli();

        long startNs = System.nanoTime();
        runConcurrentWorkers(ctx, conversationIds);
        long wall = (System.nanoTime() - startNs) / 1_000_000L;

        awaitTracesEnded(tracesEndedBefore, metrics.streamedCompletions.get(), ctx.deadlines());
        var serverSegments = computeSegmentDeltas(segmentsBefore);
        long avgTtftMs = extractServerTtftMs(serverSegments);

        // Per-row tokens/s averaged across rows — "average generation speed observed", not
        // the aggregate-throughput ratio (which biases toward longer responses).
        var tokenStats = perRequestTokenStats(ctx.agentId(), persistMarker);

        // Per-turn breakdown only when there's something to distribute over.
        // Single-turn runs collapse to a 1-row table that adds noise, not signal.
        var turnBuckets = req.turns() > 1
                ? buildTurnBuckets(metrics.turnTtftMs, metrics.turnDurationMs)
                : null;

        int total = req.concurrency() * req.turns();
        var firstFailure = metrics.firstFailure();
        return new Result(
                req.path(),
                total,
                metrics.success.get(),
                metrics.error.get(),
                metrics.queued.get(),
                wall,
                total > 0 ? metrics.totalDuration.get() / total : 0,
                metrics.minDur.get() == Long.MAX_VALUE ? 0 : metrics.minDur.get(),
                metrics.maxDur.get() == Long.MIN_VALUE ? 0 : metrics.maxDur.get(),
                avgTtftMs,
                meanOfRecorded(metrics.turnTtftMs),
                meanOfRecorded(metrics.turnDurationMs),
                tokenStats.avgVisibleTokens(),
                tokenStats.avgReasoningTokens(),
                tokenStats.avgRate(),
                tokenStats.promptTokens(),
                tokenStats.completionTokens(),
                tokenStats.costUsd(),
                turnBuckets,
                serverSegments,
                firstFailure == null ? null : firstFailure.reason(),
                firstFailure == null ? null : firstFailure.turn(),
                metrics.refused.get());
    }

    /**
     * The conversations a run's clients talk in, made before its clock starts: a client on {@link Path#TURN}
     * subscribes to its conversation before its first turn, and one on {@link Path#STREAM} names its own too, so a
     * run on each path does the same work but for how the frames travel.
     */
    private static long[] createConversations(long agentId, int count) {
        // Committed before the turns, which look them up on request threads; Tx.run would join a transaction the
        // caller's thread held and leave them uncommitted.
        return Tx.inOwnTransaction(() -> {
            var agent = AgentService.findById(agentId);
            var ids = new long[count];
            for (int i = 0; i < count; i++) {
                ids[i] = ConversationService.create(agent, ChannelType.WEB.value, LOADTEST_USERNAME).id;
            }
            return ids;
        });
    }

    /** Mean of the entries a successful turn recorded ({@code >= 0}), or 0 when none did. */
    private static long meanOfRecorded(long[][] perWorkerTurn) {
        long sum = 0;
        long count = 0;
        for (var worker : perWorkerTurn) {
            for (long value : worker) {
                if (value < 0) continue;
                sum += value;
                count++;
            }
        }
        return count > 0 ? sum / count : 0;
    }

    /**
     * Setup the harness (when in mock mode) and the {@code __loadtest__}
     * agent + provider config in a committed transaction so HTTP request
     * threads can read them. Returns the agent id used by all workers.
     */
    private static AgentSetup setupLoadtestAgent(Request req) throws IOException {
        if (req.toolAgent() && !req.realProvider()) {
            throw new IllegalArgumentException("toolAgent requires a real provider (provider+model)");
        }
        if (req.hasNamedAgent() && !req.realProvider()) {
            throw new IllegalArgumentException("agentName requires a real provider (provider+model)");
        }
        if (req.hasNamedAgent() && req.toolAgent()) {
            // toolAgent pins the surface to loadtest_sleep; agentName exists to
            // ship a real one. Honoring both would silently drop one.
            throw new IllegalArgumentException("agentName and toolAgent are mutually exclusive");
        }
        var mockPort = req.realProvider() ? -1 : ensureHarnessStarted();
        if (!req.realProvider()) LoadTestHarness.setScenario(req.scenario());
        var realProviderName = (req.provider() == null || req.provider().isBlank())
                ? DEFAULT_REAL_PROVIDER : req.provider();
        var agentName = req.toolAgent() ? LOADTEST_TOOLS_AGENT_NAME : LOADTEST_AGENT_NAME;
        return Tx.inOwnTransaction(() -> {
            // Register loadtest_sleep for a tools run WITHOUT switching the
            // agent off the real provider: the flag only drives tool
            // registration (ToolRegistrationJob, re-run as a side effect);
            // disable() flips it back and unregisters the tool on teardown.
            if (req.toolAgent()) {
                ConfigService.setWithSideEffects("provider.loadtest-mock.enabled", "true");
            }
            if (req.hasNamedAgent()) return bindNamedAgentInner(req, realProviderName);
            long id = req.realProvider()
                    ? ensureLoadtestAgentRealInner(realProviderName, req.model(), agentName)
                    : ensureLoadtestAgentInner(mockPort);
            excludeHarnessAgentsFromDashboard();
            return new AgentSetup(id, null, null, null);
        });
    }

    /**
     * Point the run at an existing agent, overriding its provider and model for
     * the duration and returning what {@link #restoreNamedAgent} needs to put
     * back. Unlike the benchmark twins this agent is not ours to keep — it takes
     * no name short-circuit in {@link agents.ToolRegistry#getToolDefsForAgent}, which is
     * the entire point, but it also means its configuration outlives the run.
     */
    private static AgentSetup bindNamedAgentInner(Request req, String providerName) {
        var agent = Agent.findByName(req.agentName());
        if (agent == null) {
            throw new IllegalArgumentException("agent not found: " + req.agentName());
        }
        return applyBinding(agent, providerName, req.model());
    }

    /**
     * Overwrite an agent's provider and model, returning what puts them back.
     * Split from its transaction wrapper so the round-trip is testable without
     * nesting a transaction inside the test's own — restoring a real agent's
     * configuration is the destructive half of this feature and is worth
     * covering directly.
     *
     * <p>Caller owns the transaction.
     */
    public static AgentSetup applyBinding(Agent agent, String provider, @Nullable String model) {
        var setup = new AgentSetup(agent.id, agent.name, agent.modelProvider, agent.modelId);
        agent.modelProvider = provider;
        agent.modelId = model;
        agent.save();
        return setup;
    }

    /** Put back what {@link #applyBinding} replaced. Caller owns the transaction. */
    public static void applyRestore(Agent agent, AgentSetup setup) {
        agent.modelProvider = setup.savedProvider();
        agent.modelId = setup.savedModel();
        agent.save();
    }

    /**
     * Undo {@link #bindNamedAgentInner}. No-op for benchmark-twin runs, which own
     * their agent outright. Swallows its own failure deliberately: this runs in a
     * finally, and masking the run's real exception with a restore failure would
     * hide why the run died.
     */
    private static void restoreNamedAgent(AgentSetup setup) {
        if (setup == null || setup.namedAgent() == null) return;
        try {
            Tx.inOwnTransaction(() -> {
                var agent = Agent.findByName(setup.namedAgent());
                // Null when the agent was deleted mid-run — nothing to hand back.
                if (agent != null) applyRestore(agent, setup);
            });
        } catch (RuntimeException t) {
            Logger.error(t, "Failed to restore provider/model on agent %s — it is left on the "
                    + "loadtest override (%s/%s)", setup.namedAgent(),
                    setup.savedProvider(), setup.savedModel());
        }
    }

    private static IntFunction<String> resolveMessageStrategy(Request req) {
        var defaultMsg = req.toolAgent() ? DEFAULT_TOOL_USER_MESSAGE : DEFAULT_USER_MESSAGE;
        var userMessage = (req.userMessage() == null || req.userMessage().isBlank())
                ? defaultMsg : req.userMessage();
        boolean variedPrompts = req.prompts() != null && !req.prompts().isEmpty();
        return variedPrompts
                ? idx -> req.prompts().get(idx)
                : _ -> userMessage;
    }

    /**
     * Single sequential turn, in a conversation of its own, on the run's path: stabilizes agent lookup, provider
     * cache, session affinity, and JIT before concurrent workers start. Snapshot
     * before/restore after so only the warmup sample is dropped — data
     * accumulated by prior runs (or by real chat traffic the operator cares
     * about) survives.
     */
    private static void runWarmup(WorkerCtx ctx) {
        long conversationId = createConversations(ctx.agentId(), 1)[0];
        var resetPoint = LatencyStats.captureResetPoint();
        long endedBefore = readSegmentSnapshot("web", TRACE_ENDED)[0];
        LoadTestFailures.watch(conversationId);
        LoadTestTurnClient.Outcome outcome;
        try (var driver = openDriver(ctx, conversationId, WARMUP_TIMEOUT)) {
            outcome = driver.runTurn(turnBody(ctx.agentId(), ctx.messageFor().apply(0), conversationId));
            // Not counted, but reported: a provider failing from the start fails its calls here first, and those
            // failures can open its breaker before any measured turn reaches it (JF-1450).
            if (!outcome.completed()) ctx.metrics().failed(WARMUP_TURN, reasonFor(conversationId, outcome));
        } finally {
            LoadTestFailures.unwatch(conversationId);
        }
        // Its sample is recorded after the reset otherwise, and counted as the run's.
        awaitTracesEnded(endedBefore, outcome.completed() && !outcome.queued() ? 1 : 0, ctx.deadlines());
        resetPoint.run();
    }

    /** Why the turn in {@code conversationId} failed: what the server saw it end on, else what its client saw. */
    private static LoadTestFailures.Reason reasonFor(long conversationId, LoadTestTurnClient.Outcome outcome) {
        var error = LoadTestFailures.take(conversationId);
        if (error != null) return LoadTestFailures.reasonOf(error);
        var failure = outcome.failure();
        return new LoadTestFailures.Reason(failure != null ? failure : "no reason was recorded", false);
    }

    /**
     * Snapshot all tracked segments BEFORE workers fire so we can subtract
     * at the end and get this-run-only deltas. The warmup resetPoint only
     * drops the warmup contribution; histograms still carry whatever was
     * there from prior runs / real chat traffic.
     */
    private static LinkedHashMap<String, long[]> snapshotTrackedSegments() {
        var segmentsBefore = new LinkedHashMap<String, long[]>();
        for (var seg : TRACKED_SEGMENTS) {
            segmentsBefore.put(seg, readSegmentSnapshot("web", seg));
        }
        return segmentsBefore;
    }

    /**
     * Compute this-run deltas across all tracked segments. The histograms
     * already aggregate per-request values, so sum_ms / count IS the
     * arithmetic mean of per-request samples — what we want for dominant-
     * segment diagnosis. Order is preserved (LinkedHashMap) so the
     * breakdown renders in pipeline order rather than alphabetical.
     */
    private static ArrayList<SegmentBreakdown> computeSegmentDeltas(
            LinkedHashMap<String, long[]> segmentsBefore) {
        var serverSegments = new ArrayList<SegmentBreakdown>(TRACKED_SEGMENTS.length);
        for (var entry : segmentsBefore.entrySet()) {
            var before = entry.getValue();
            var after = readSegmentSnapshot("web", entry.getKey());
            long countDelta = after[0] - before[0];
            long sumDelta = after[1] - before[1];
            long meanMs = countDelta > 0 ? sumDelta / countDelta : 0;
            serverSegments.add(new SegmentBreakdown(entry.getKey(), countDelta, sumDelta, meanMs));
        }
        return serverSegments;
    }

    /**
     * Wait until {@code expected} more turns have ended their traces. A turn's segments reach {@link LatencyStats} only
     * at {@code LatencyTrace.end()}, after its terminal frame is out, so its client can return first: without the
     * wait, the deltas miss turns the clients timed, and cleanup can delete a conversation under a turn still ending.
     * Bounded, since a turn with no trace, such as a slash command's, never arrives.
     */
    private static void awaitTracesEnded(long endedBefore, int expected, ScheduledExecutorService scheduler) {
        long giveUpAt = System.nanoTime() + TRACE_END_WAIT.toNanos();
        while (readSegmentSnapshot("web", TRACE_ENDED)[0] - endedBefore < expected && System.nanoTime() < giveUpAt) {
            if (!LoadTestTurnClient.pause(scheduler)) return;
        }
    }

    private static long extractServerTtftMs(List<SegmentBreakdown> serverSegments) {
        var ttftSeg = serverSegments.stream()
                .filter(s -> "ttft".equals(s.segment())).findFirst().orElse(null);
        return ttftSeg != null ? ttftSeg.meanMs() : 0;
    }

    /**
     * Per-worker, per-turn metric arrays plus aggregate counters. Heap is
     * trivial: at the configured ceiling (c=100, t=50) this is 100*50*8*2 =
     * 80 KB. Arrays pre-filled with -1 so error/timeout slots are distinguishable
     * from real 0-ms readings during aggregation.
     */
    private static final class RunMetrics {
        final AtomicInteger success = new AtomicInteger();
        final AtomicInteger error = new AtomicInteger();
        /** Measured turns that ended on an open breaker's refusal. */
        final AtomicInteger refused = new AtomicInteger();
        private final AtomicReference<@Nullable Failure> firstAnswered = new AtomicReference<>();
        private final AtomicReference<@Nullable Failure> firstRefused = new AtomicReference<>();
        final AtomicInteger queued = new AtomicInteger();
        /** Turns that completed after starting at once, each of which records {@link #TRACE_ENDED} when it ends. */
        final AtomicInteger streamedCompletions = new AtomicInteger();
        final AtomicLong totalDuration = new AtomicLong();
        final AtomicLong minDur = new AtomicLong(Long.MAX_VALUE);
        final AtomicLong maxDur = new AtomicLong(Long.MIN_VALUE);
        final long[][] turnTtftMs;
        final long[][] turnDurationMs;

        RunMetrics(int concurrency, int turns) {
            turnTtftMs = new long[concurrency][turns];
            turnDurationMs = new long[concurrency][turns];
            for (int w = 0; w < concurrency; w++) {
                Arrays.fill(turnTtftMs[w], -1L);
                Arrays.fill(turnDurationMs[w], -1L);
            }
        }

        void failed(String turn, LoadTestFailures.Reason reason) {
            (reason.refused() ? firstRefused : firstAnswered).compareAndSet(null, new Failure(turn, reason.text()));
        }

        /** The first failure the provider answered with, else the first refusal: a refusal only repeats earlier ones. */
        @Nullable Failure firstFailure() {
            var answered = firstAnswered.get();
            return answered != null ? answered : firstRefused.get();
        }
    }

    /** A failed turn's reason, and which turn it was ({@link #WARMUP_TURN} or {@code measured turn <n>}). */
    private record Failure(String turn, String reason) {}

    /**
     * Per-run worker context, created once per run() and passed to every worker so the
     * worker / turn methods stay readable; immutable references throughout.
     */
    private record WorkerCtx(Request req, String baseUrl, String sessionCookie,
                              long agentId, IntFunction<String> messageFor,
                              OkHttpClient client, RunMetrics metrics,
                              ScheduledExecutorService deadlines) {}

    private static void runConcurrentWorkers(WorkerCtx ctx, long[] conversationIds) throws InterruptedException {
        var latch = new CountDownLatch(ctx.req().concurrency());
        try (ExecutorService exec = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int w = 0; w < ctx.req().concurrency(); w++) {
                final int workerIdx = w;
                exec.submit(() -> runWorker(workerIdx, conversationIds[workerIdx], ctx, latch));
            }
            latch.await();
        }
    }

    /**
     * One simulated client: its turns in order, in one conversation, so each resumes the
     * conversation the last one grew (loading prior messages, growing the assembled prompt,
     * hitting any provider-side prompt cache).
     */
    private static void runWorker(int workerIdx, long conversationId, WorkerCtx ctx, CountDownLatch latch) {
        try (var driver = openDriver(ctx, conversationId, TURN_TIMEOUT)) {
            for (int t = 0; t < ctx.req().turns(); t++) {
                runTurn(workerIdx, t, ctx, driver, conversationId);
            }
        } finally {
            latch.countDown();
        }
    }

    /** One simulated client's way of running a turn, on its run's {@link Path}. */
    interface TurnDriver extends AutoCloseable {
        LoadTestTurnClient.Outcome runTurn(String body);

        @Override
        default void close() {}
    }

    @MustBeClosed
    private static TurnDriver openDriver(WorkerCtx ctx, long conversationId, Duration timeout) {
        if (ctx.req().path() == Path.TURN) {
            return new LoadTestTurnClient(ctx.client(), ctx.baseUrl(), ctx.sessionCookie(), conversationId,
                    ctx.req().compress(), ctx.deadlines(), timeout);
        }
        return body -> {
            long waiting = System.nanoTime();
            // Never busy here, since this path releases before its terminal frame; asked anyway, so a run on each
            // path sends the server the same requests.
            var notIdle = LoadTestTurnClient.awaitIdle(ctx.client(), ctx.baseUrl(), ctx.sessionCookie(), conversationId,
                    ctx.deadlines(), timeout);
            if (notIdle != null) {
                return LoadTestTurnClient.Outcome.failed(-1, (System.nanoTime() - waiting) / 1_000_000L, notIdle);
            }
            return streamTurn(ctx.client(), ctx.baseUrl(), ctx.sessionCookie(), body, ctx.req().compress(), timeout);
        };
    }

    private static String turnBody(long agentId, String message, long conversationId) {
        var body = new JsonObject();
        body.addProperty("agentId", agentId);
        body.addProperty("message", message);
        body.addProperty(FIELD_CONVERSATION_ID, conversationId);
        return body.toString();
    }

    private static void runTurn(int workerIdx, int t, WorkerCtx ctx, TurnDriver driver, long conversationId) {
        var body = turnBody(ctx.agentId(), ctx.messageFor().apply(t), conversationId);
        // A failure an earlier turn recorded after its client gave up on it is not this turn's.
        LoadTestFailures.take(conversationId);
        long t0 = System.nanoTime();
        LoadTestTurnClient.Outcome outcome;
        try {
            outcome = driver.runTurn(body);
        } catch (RuntimeException e) {
            outcome = LoadTestTurnClient.Outcome.failed(-1, (System.nanoTime() - t0) / 1_000_000L,
                    "the turn threw " + e.getClass().getSimpleName() + (e.getMessage() == null ? "" : ": " + e.getMessage()));
        }
        var metrics = ctx.metrics();
        long d = outcome.durationMs();
        metrics.totalDuration.addAndGet(d);
        updateMinMax(metrics.minDur, metrics.maxDur, d);
        if (outcome.queued()) metrics.queued.incrementAndGet();
        if (outcome.completed()) {
            metrics.success.incrementAndGet();
            if (!outcome.queued()) metrics.streamedCompletions.incrementAndGet();
            metrics.turnDurationMs[workerIdx][t] = d;
            if (outcome.ttftMs() >= 0 && !outcome.queued()) metrics.turnTtftMs[workerIdx][t] = outcome.ttftMs();
        } else {
            metrics.error.incrementAndGet();
            var reason = reasonFor(conversationId, outcome);
            if (reason.refused()) metrics.refused.incrementAndGet();
            metrics.failed("measured turn " + (t + 1), reason);
        }
    }

    /**
     * One turn on {@link Path#STREAM}: send the /api/chat/stream request and read its SSE
     * response to the end. A failed turn is still HTTP 200: the chat stream reports it as an
     * error frame and never sends the complete frame. A completed turn is timed to its complete
     * frame, as {@link Path#TURN} times one, not to the close of the response after it.
     */
    private static LoadTestTurnClient.Outcome streamTurn(OkHttpClient client, String baseUrl, String sessionCookie,
                                                         String turnBody, boolean compress, Duration timeout) {
        long t0 = System.nanoTime();
        long completedAt = -1;
        long ttftMs = -1;
        String failure;
        try {
            var builder = new okhttp3.Request.Builder()
                    .url(baseUrl + "/api/chat/stream")
                    .header("Cookie", sessionCookie)
                    .post(RequestBody.create(turnBody, JSON_MEDIA_TYPE));
            if (compress) builder.header("Accept-Encoding", "br, gzip");
            var call = client.newCall(builder.build());
            call.timeout().timeout(timeout.toNanos(), TimeUnit.NANOSECONDS);
            try (var resp = call.execute()) {
                if (resp.code() == 200) {
                    var read = consumeSseStream(resp.body(), t0);
                    completedAt = read.completedAtNanos();
                    ttftMs = read.ttftMs();
                    var endedBy = read.endedBy();
                    failure = endedBy != null ? endedBy : STREAM_TURN + " ended without a complete frame";
                } else {
                    failure = LoadTestTurnClient.refusal(STREAM_TURN, resp.code(), resp.body().string());
                }
            }
        } catch (IOException e) {
            // No answer, or the stream broke off before it ended: a failed turn.
            failure = STREAM_TURN + " failed: " + e.getMessage();
        }
        boolean completed = completedAt >= 0;
        long end = completed ? completedAt : System.nanoTime();
        return new LoadTestTurnClient.Outcome(completed, false, ttftMs, (end - t0) / 1_000_000L,
                completed ? null : failure);
    }

    /**
     * Result of streaming-parsing one SSE response body.
     *
     * <p>{@code ttftMs} is the client-side wall-clock from request-send to the
     * first {@code type:"token"} frame. {@code -1} means no token frame was
     * observed (the stream ended without any visible content — e.g. an
     * error response, or an empty completion). Distinct from the server-side
     * {@code web/ttft} histogram, which excludes the network round-trip.
     *
     * <p>{@code completedAtNanos} is when the {@code type:"complete"} frame arrived — the only
     * signal that the turn succeeded — or {@code -1} when it never did. {@code endedBy} is the
     * reason the first {@code error} or {@code stopped} frame gives, null when none came.
     */
    private record SseConsumeResult(long ttftMs, long completedAtNanos, @Nullable String endedBy) {}

    /**
     * Read the SSE response body line-by-line, timestamping the first token frame for TTFT and
     * the complete frame for the turn's end. Drains to EOF, so a stream that breaks off after
     * its complete frame still fails the turn.
     *
     * <p>Uses substring matching on the raw {@code data:} line as a cheap
     * pre-filter before parsing JSON — token frames fire 50-200/sec per
     * stream and parsing every one with Gson is wasted work when we only
     * need the first one.
     */
    private static SseConsumeResult consumeSseStream(ResponseBody body, long t0Nanos)
            throws IOException {
        long ttftMs = -1L;
        long completedAt = -1L;
        String endedBy = null;
        try (var source = body.source()) {
            String line;
            while ((line = source.readUtf8Line()) != null) {
                if (line.length() < 7 || !line.startsWith("data: ")) continue;
                var jsonStr = line.substring(6);
                if (ttftMs < 0 && jsonStr.contains("\"type\":\"token\"")) {
                    ttftMs = (System.nanoTime() - t0Nanos) / 1_000_000L;
                }
                if (completedAt < 0 && jsonStr.contains("\"type\":\"complete\"")) {
                    completedAt = System.nanoTime();
                }
                if (endedBy == null && (jsonStr.contains("\"type\":\"error\"") || jsonStr.contains("\"type\":\"stopped\""))) {
                    try {
                        endedBy = LoadTestTurnClient.endedBy(JsonParser.parseString(jsonStr).getAsJsonObject());
                    } catch (RuntimeException _) {
                        // Not a frame it can read; the turn still failed for want of its complete frame.
                    }
                }
            }
        }
        return new SseConsumeResult(ttftMs, completedAt, endedBy);
    }

    /**
     * Aggregate per-turn metrics across all workers into one
     * {@link TurnBucket} per turn position. {@code count} reflects only the
     * turns that succeeded at this position — error/timeout slots (recorded as
     * {@code -1} in the input arrays) are excluded so percentiles aren't
     * polluted by sentinel values.
     */
    private static List<TurnBucket> buildTurnBuckets(
            long[][] turnTtftMs, long[][] turnDurationMs) {
        int turns = turnDurationMs[0].length;
        int workers = turnDurationMs.length;
        var buckets = new ArrayList<TurnBucket>(turns);
        for (int t = 0; t < turns; t++) {
            var ttfts = new ArrayList<Long>(workers);
            var durations = new ArrayList<Long>(workers);
            for (int w = 0; w < workers; w++) {
                if (turnDurationMs[w][t] >= 0) durations.add(turnDurationMs[w][t]);
                if (turnTtftMs[w][t] >= 0) ttfts.add(turnTtftMs[w][t]);
            }
            var ttftStats = computeStats(ttfts);
            var durStats = computeStats(durations);
            buckets.add(new TurnBucket(
                    t + 1, durations.size(), ttfts.size(),
                    ttftStats[0], ttftStats[1], ttftStats[2],
                    durStats[0], durStats[1], durStats[2]));
        }
        return buckets;
    }

    /**
     * Compute {@code [mean, p50, p95]} for a list of millisecond values.
     * Returns zeros for an empty input. Percentile uses nearest-rank with a
     * clamped index, so c=5 workers correctly maps p95 to the worst sample
     * (rank 5 → index 4) without an out-of-bounds for small samples.
     */
    private static long[] computeStats(List<Long> values) {
        if (values.isEmpty()) return new long[]{0L, 0L, 0L};
        var sorted = values.stream().sorted().toList();
        long mean = (long) sorted.stream().mapToLong(Long::longValue).average().orElse(0);
        long p50 = sorted.get(Math.min(sorted.size() - 1, sorted.size() / 2));
        int p95Idx = Math.min(sorted.size() - 1, (int) Math.ceil(sorted.size() * 0.95) - 1);
        long p95 = sorted.get(Math.max(0, p95Idx));
        return new long[]{mean, p50, p95};
    }

    /**
     * Read the {@code count} and {@code sum_ms} for one channel/segment cell
     * from {@link utils.LatencyStats#snapshot()}. Returned as a 2-element
     * {@code long[]} so callers can compute deltas without allocating a
     * record. Returns {@code {0, 0}} when the cell is absent — the loadtest
     * may snapshot a freshly-reset stats surface that has not yet seen
     * the segment.
     */
    private static long[] readSegmentSnapshot(String channel, String segment) {
        try {
            var snap = LatencyStats.snapshot();
            var ch = snap.getAsJsonObject(channel);
            if (ch == null) return new long[]{0L, 0L};
            var seg = ch.getAsJsonObject(segment);
            if (seg == null) return new long[]{0L, 0L};
            return new long[]{seg.get("count").getAsLong(), seg.get("sum_ms").getAsLong()};
        } catch (Exception _) {
            return new long[]{0L, 0L};
        }
    }

    /**
     * {@link #perRequestTokenStats} return shape.
     *
     * <p>{@code avgVisibleTokens} = mean of visible response tokens
     * (completion minus reasoning, clamped to ≥ 0). {@code avgReasoningTokens}
     * = mean of model-reported reasoning tokens, surfaced so operators can
     * see "the model burned 3000 reasoning tokens to write 70 visible
     * tokens" rather than that being silently rolled into the rate.
     * {@code avgRate} = mean of per-request {@code visibleTokens / streamBodyMs * 1000}.
     */
    private record TokenStats(long avgVisibleTokens, long avgReasoningTokens, double avgRate,
                              long promptTokens, long completionTokens, double costUsd) {}

    /** Same chars-per-token heuristic used by SystemPromptAssembler.approxTokens. */
    private static long approxTokens(int chars) {
        return Math.round(chars / 4.0);
    }

    /**
     * Average per-row token counts AND per-request tokens-per-second across
     * the assistant messages this run persisted under the loadtest agent.
     *
     * <p>The "visible token count" used for the rate is derived from the
     * stored {@code Message.content} length (chars/4), NOT from the
     * provider-reported {@code completion} field. Provider accounting is
     * unreliable across reasoning models: gemini-3-flash-preview through
     * ollama-cloud, for instance, reports ~6900 completion tokens with
     * ~1500 reasoning tokens for a 50-word visible answer (288 chars,
     * ~70 visible tokens). The remaining ~5300 tokens are internal
     * "verbose thinking" the provider bills for but doesn't tag as
     * reasoning. Trusting completion would inflate the visible-token
     * rate by 50-100x; trusting (completion - reasoning) is still off by
     * ~70x. Char count IS the truth for "what the user sees".
     *
     * <p>Reasoning is computed as {@code completion - visible_chars_estimate}
     * — a more honest estimate of internal model work than the provider's
     * partial {@code reasoning_tokens} field. Operators comparing models
     * see "model A: 70 visible / 6800 internal" which captures the actual
     * compute spent, not just the slice the provider chose to label.
     *
     * <p>Rate is per-request {@code visible_chars_estimate / streamBodyMs * 1000},
     * arithmetically averaged across rows — "average generation speed
     * observed across requests".
     *
     * <p>Off the per-request hot path; the JPA round-trip happens once,
     * after the workers have already reported their wall-clock times.
     */
    private static TokenStats perRequestTokenStats(long agentId, long sinceMillis) {
        try {
            return Tx.inOwnTransaction(() -> aggregateTokenStats(agentId, sinceMillis));
        } catch (RuntimeException _) {
            return new TokenStats(0L, 0L, 0.0, 0L, 0L, 0.0);
        }
    }

    private static TokenStats aggregateTokenStats(long agentId, long sinceMillis) {
        @SuppressWarnings("unchecked")
        List<Object[]> rows = JPA.em().createQuery(
                "SELECT m.content, m.usageJson FROM Message m "
                + "WHERE m.conversation.agent.id = :aid "
                + "AND m.role = 'assistant' "
                + "AND m.usageJson IS NOT NULL "
                + "AND m.createdAt >= :since")
            .setParameter("aid", agentId)
            .setParameter("since", Instant.ofEpochMilli(sinceMillis))
            .getResultList();
        long visSum = 0;
        long reasonSum = 0;
        long tokCount = 0;
        double rateSum = 0.0;
        long rateCount = 0;
        long promptSum = 0;
        long completionSum = 0;
        double costSum = 0.0;
        for (var row : rows) {
            var parsed = parseTokenRow(row);
            if (parsed == null) continue;
            visSum += parsed.visible();
            reasonSum += parsed.internal();
            tokCount++;
            if (parsed.rate() > 0) {
                rateSum += parsed.rate();
                rateCount++;
            }
            promptSum += parsed.prompt();
            completionSum += parsed.completion();
            costSum += parsed.costUsd();
        }
        return new TokenStats(
                tokCount > 0 ? visSum / tokCount : 0L,
                tokCount > 0 ? reasonSum / tokCount : 0L,
                rateCount > 0 ? rateSum / rateCount : 0.0,
                promptSum, completionSum, costSum);
    }

    /** Per-row token accounting extracted from a Message: visible tokens, "internal" (provider billed but not visible), and the per-second rate (0 when undefined). */
    private record RowTokenStats(long visible, long internal, double rate,
                                 long prompt, long completion, double costUsd) {}

    private static @Nullable RowTokenStats parseTokenRow(Object[] row) {
        try {
            var content = (String) row[0];
            var json = (String) row[1];
            var obj = JsonParser.parseString(json).getAsJsonObject();
            long visible = approxTokens(content == null ? 0 : content.length());
            long completion = longOf(obj, "completion");
            long promptTokens = longOf(obj, "prompt");
            // JCLAW-901 writes costUsd only when the provider reported one, so its absence
            // means "not billed / not reported", never "free".
            double costUsd = obj.has("costUsd") ? obj.get("costUsd").getAsDouble() : 0d;
            // A fallback's calls sit beside the reply's own (JF-1251), and the run paid for them too.
            if (obj.get("failover") instanceof JsonObject failover) {
                completion += longOf(failover, "completion");
                promptTokens += longOf(failover, "prompt");
                if (failover.has("costUsd")) costUsd += failover.get("costUsd").getAsDouble();
            }
            // completion - visible = what the provider billed for but didn't show the user;
            // truer than its reasoning field, which some models under-report.
            long internal = Math.max(0L, completion - visible);
            double rate = 0.0;
            if (visible > 0) {
                long denomMs = extractDenominatorMs(obj);
                if (denomMs > 0) {
                    rate = (visible * 1000.0) / denomMs;
                }
            }
            return new RowTokenStats(visible, internal, rate, promptTokens, completion, costUsd);
        } catch (Exception _) {
            return null;
        }
    }

    private static long longOf(JsonObject obj, String key) {
        return obj.has(key) ? obj.get(key).getAsLong() : 0L;
    }

    private static long extractDenominatorMs(JsonObject obj) {
        if (obj.has("streamBodyMs")) return obj.get("streamBodyMs").getAsLong();
        if (obj.has("durationMs")) return obj.get("durationMs").getAsLong();
        return 0L;
    }

    private static void updateMinMax(AtomicLong minA, AtomicLong maxA, long v) {
        long cur;
        do { cur = minA.get(); if (v >= cur) break; } while (!minA.compareAndSet(cur, v));
        do { cur = maxA.get(); if (v <= cur) break; } while (!maxA.compareAndSet(cur, v));
    }

    private static int ensureHarnessStarted() throws IOException {
        if (!LoadTestHarness.isRunning()) {
            int portCfg = ConfigService.getInt("provider.loadtest-mock.port", 19999);
            LoadTestHarness.start(portCfg);
        }
        return LoadTestHarness.port();
    }

    private static long ensureLoadtestAgentInner(int mockPort) {
        ConfigService.set(PROVIDER_PREFIX + LOADTEST_PROVIDER + ".baseUrl",
                "http://127.0.0.1:" + mockPort + "/v1");
        ConfigService.set(PROVIDER_PREFIX + LOADTEST_PROVIDER + ".apiKey", "mock");
        ConfigService.set(PROVIDER_PREFIX + LOADTEST_PROVIDER + ".models",
                "[{\"id\":\"" + LOADTEST_MODEL + "\",\"name\":\"Load Test Mock\","
                + "\"maxTokens\":0,\"contextWindow\":128000,"
                + "\"promptPrice\":0,\"completionPrice\":0,"
                + "\"supportsThinking\":false,\"effectiveThinkingLevels\":[]}]");

        ProviderRegistry.refresh();

        var agent = Agent.findByName(LOADTEST_AGENT_NAME);
        if (agent == null) {
            agent = new Agent();
            agent.name = LOADTEST_AGENT_NAME;
        }
        agent.modelProvider = LOADTEST_PROVIDER;
        agent.modelId = LOADTEST_MODEL;
        agent.enabled = true;
        agent.save();
        return agent.id;
    }

    /**
     * Real-provider twin of {@link #ensureLoadtestAgentInner}: leaves
     * {@code provider.<name>.*} alone (DefaultConfigJob and operator
     * configuration seed those at boot or via the Settings UI) and just
     * rebinds the {@code __loadtest__} agent to the requested provider with
     * the requested model. The agent name stays
     * {@link #LOADTEST_AGENT_NAME} so the API-layer hide/reject filters
     * still apply, and so {@link #cleanupConversations} can find data from
     * either run mode through one query.
     *
     * <p>{@code providerName} must match a registered provider in
     * {@link llm.ProviderRegistry} (e.g. {@code ollama-local},
     * {@code ollama-cloud}, {@code openrouter}, {@code together}). Validation
     * is intentionally lazy — an unknown name fails at chat time with the
     * provider's own clear error rather than a duplicated up-front check
     * here that could rot out of sync with the registry.
     */
    private static long ensureLoadtestAgentRealInner(String providerName, @Nullable String model, String agentName) {
        if (model == null || model.isBlank()) {
            throw new IllegalArgumentException(
                    "model is required when realProvider=true");
        }
        var agent = Agent.findByName(agentName);
        if (agent == null) {
            agent = new Agent();
            agent.name = agentName;
        }
        agent.modelProvider = providerName;
        agent.modelId = model;
        agent.enabled = true;
        agent.save();
        return agent.id;
    }

    /**
     * Mint a PLAY_SESSION cookie value server-side with admin credentials,
     * matching the format {@link play.mvc.CookieSessionStore#save} produces
     * after a successful login. Used by the loadtest workers to drive
     * authenticated chat traffic without an HTTP login round-trip.
     *
     * <p>Minted in-process rather than via {@code POST /api/auth/login} (JCLAW-181): the
     * admin password is a PBKDF2 hash in the Config DB (commit caf9422), so there is no
     * plaintext to log in with. Signing with {@link play.Play#secretKey} produces a cookie
     * {@link controllers.AuthCheck} accepts identically to a real login.
     *
     * <p>Session data: only the keys {@code AuthCheck} actually checks.
     */
    @SuppressWarnings("java:S112") // Play's CookieDataCodec.encode declares throws Exception; rewrapping is noise for a test-only helper
    private static String mintAdminSessionCookie() throws Exception {
        var data = new LinkedHashMap<String, String>();
        data.put("authenticated", "true");
        data.put("username", LOADTEST_USERNAME);
        // Play's CookieSessionStore.restore discards the ENTIRE session when
        // application.session.maxAge is set and the cookie carries no timestamp, so
        // "authenticated" never survives and every request 401s with nothing logged
        // server-side (a 401 never reaches a handler). Scope.Session.TS_KEY is
        // package-private, hence the literal.
        if (Scope.COOKIE_EXPIRE != null) {
            long expiry = AppClock.now().toEpochMilli()
                    + Time.parseDuration(Scope.COOKIE_EXPIRE) * 1000L;
            data.put("___TS", Long.toString(expiry));
        }
        // JCLAW-1034 rejects a cookie whose credential generation does not match, and
        // JCLAW-1159 rejects one with no session id at all — both are refused before any
        // handler runs, so a hand-built cookie without them 401s with nothing logged.
        controllers.ApiAuthController.stampSessionClaims(data);
        var sessionData = CookieDataCodec.encode(data);
        var sign = Crypto.sign(sessionData, Play.secretKey.getBytes());
        return "PLAY_SESSION=" + sign + "-" + sessionData;
    }

    /**
     * Disable the mock provider so LoadTestSleepTool is unregistered from
     * the tool list. Runs in its own transaction.
     */
    public static void disable() {
        try {
            Tx.inOwnTransaction(() -> {
                ConfigService.setWithSideEffects("provider.loadtest-mock.enabled", "false");
            });
        } catch (RuntimeException e) {
            Logger.warn("Loadtest disable failed: %s", e.getMessage());
        }
        forgetMockBreaker();
    }

    /**
     * Drop the mock provider's circuit breaker from the registry (JCLAW-1194). The first mock
     * call mints {@code llm:loadtest-mock} like any provider, and the dashboard would show it
     * until restart for a provider that no longer exists. Only the mock's: a real provider's
     * window describes something the operator is using. An outage announced for it ends with it.
     */
    public static void forgetMockBreaker() {
        var name = LlmResilience.breakerName(LOADTEST_PROVIDER);
        CircuitBreakers.remove(name);
        OperatorAlerts.onBreakerForgotten(name);
    }

    /**
     * Keep harness traffic out of the Chat Performance dashboard (JCLAW-942). That panel
     * reads persisted samples to describe how the operator's own agents behave, and a load
     * test is not that: one c=100 run wrote 60,436 rows against 146 from real chat, so the
     * percentiles it showed were synthetic almost end to end.
     *
     * <p>Registered per run rather than resolved once at boot because the agents are
     * provisioned lazily — before the first run there is no id to exclude. Only the
     * persisted leg is affected; the in-memory histograms still record, which is what the
     * run's own segment breakdown is computed from.
     */
    private static void excludeHarnessAgentsFromDashboard() {
        var ids = new ArrayList<String>(3);
        for (var name : List.of(LOADTEST_AGENT_NAME, LOADTEST_TOOLS_AGENT_NAME, Agent.EVALTEST_AGENT_NAME)) {
            var agent = Agent.findByName(name);
            if (agent != null) ids.add(String.valueOf(agent.id));
        }
        LatencyMetricRecorder.excludeAgents(ids);
    }

    /**
     * Delete conversations, messages, and event-log entries created by
     * load-test runs. Called explicitly via {@code DELETE /api/metrics/loadtest/data}
     * so the operator can inspect results before clearing them.
     */
    public static void cleanupConversations() {
        try {
            Tx.inOwnTransaction(() -> {
                // Sweep both benchmark agents (no-tool + single-tool twin).
                var accumulatedIds = new ArrayList<Long>();
                var conversationIds = new ArrayList<Long>();
                for (var name : List.of(LOADTEST_AGENT_NAME, LOADTEST_TOOLS_AGENT_NAME)) {
                    var agent = Agent.findByName(name);
                    if (agent == null) continue;
                    var agentConversationIds = JPA.em().createQuery(
                            "SELECT c.id FROM Conversation c WHERE c.agent = :agent", Long.class)
                            .setParameter(PARAM_AGENT, agent)
                            .getResultList();
                    conversationIds.addAll(agentConversationIds);
                    // JCLAW-135: collect message ids so their CONVERSATION_MESSAGE Lucene
                    // docs can be evicted after the delete — a bulk / cascade delete never
                    // fires Message.@PostRemove. The Conversation delete cascades
                    // chat_message_attachment + message at the DB (ON DELETE CASCADE, JCLAW-542).
                    List<Long> messageIds = JPA.em().createQuery(
                            "SELECT m.id FROM Message m WHERE m.conversation IN " +
                            "(SELECT c FROM Conversation c WHERE c.agent = :agent)", Long.class)
                            .setParameter(PARAM_AGENT, agent)
                            .getResultList();
                    ToolImageDeletion.deleteAfterCommit(agentConversationIds);
                    JPA.em().createQuery("DELETE FROM Conversation c WHERE c.agent = :agent")
                            .setParameter(PARAM_AGENT, agent)
                            .executeUpdate();
                    JPA.em().createQuery("DELETE FROM EventLog e WHERE e.agentId = :name")
                            .setParameter("name", name)
                            .executeUpdate();
                    // Samples written before the exclusion above existed — a run on a build
                    // that predates it, or the rows already in the table. Without this the
                    // dashboard keeps reporting synthetic percentiles for the whole 30-day
                    // window. LatencyMetric.agentId is the id as a string, not the name.
                    JPA.em().createQuery("DELETE FROM LatencyMetric l WHERE l.agentId = :agentId")
                            .setParameter("agentId", String.valueOf(agent.id))
                            .executeUpdate();
                    accumulatedIds.addAll(messageIds);
                }
                if (!accumulatedIds.isEmpty()) {
                    // Deferred to this transaction's commit (JCLAW-1042): the index commit is
                    // durable, so a rollback here left the docs gone and the messages alive.
                    var snapshot = List.copyOf(accumulatedIds);
                    Tx.afterCommit(() -> {
                        for (Long messageId : snapshot) {
                            LuceneIndexer.remove(LuceneIndexer.Scope.CONVERSATION_MESSAGE, messageId);
                        }
                        LuceneIndexer.commit(LuceneIndexer.Scope.CONVERSATION_MESSAGE);
                    });
                }
                // A client streaming one of them would otherwise keep its stream, heartbeats and all, for 24 h.
                Tx.afterCommit(() -> conversationIds.forEach(ConversationTurnStream::forget));
            });
        } catch (RuntimeException e) {
            Logger.warn("Loadtest conversation cleanup failed: %s", e.getMessage());
        }
    }
}
