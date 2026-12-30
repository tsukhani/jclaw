import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.zaxxer.hikari.HikariDataSource;
import llm.LlmResilience;
import models.Agent;
import models.Conversation;
import okio.Buffer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.Play;
import play.db.DB;
import play.mvc.Http;
import play.test.Fixtures;
import play.test.FunctionalTest;
import services.ConfigService;
import services.ConversationService;
import services.ConversationTurnStream;
import services.LatencyMetricRecorder;
import services.LoadTestHarness;
import services.LoadTestRunner;
import services.Tx;
import utils.CircuitBreakers;
import utils.HttpFactories;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.stream.IntStream;

/**
 * End-to-end success path of POST /api/metrics/loadtest in mock mode: the
 * controller enables the in-process mock provider, LoadTestRunner drives real
 * HTTP against this test JVM's own chat routes (the fork's virtual-thread
 * Invoker makes the nested requests deadlock-free), and the response reports
 * the aggregate counts. Existing ApiMetricsControllerTest covers the auth gate
 * and every body-validation rejection; this class covers the run itself and
 * the shape/math of the JSON the dashboard consumes.
 */
class ApiMetricsControllerLoadtestRunTest extends FunctionalTest {

    /** The one number each recorded request names: its conversation. */
    private static final Pattern NUMBER = Pattern.compile("\\d+");

    @BeforeEach
    void setup() {
        Fixtures.deleteDatabase();
        // The workers' minted session cookie is refused (401 password_unset) until an
        // admin password exists.
        AuthFixture.seedAdminPassword("loadtest-pw");
    }

    @AfterEach
    void releaseHarness() {
        AuthFixture.clearAdminPassword();
        LoadTestHarness.stop();
        LoadTestRunner.cleanupConversations();
        LoadTestRunner.forgetMockBreaker();
        LatencyMetricRecorder.clear();
    }

    /** Loopback origin + X-Loadtest-Auth carrying application.secret — the
     *  LoadtestAuthCheck gate (mirrors ApiMetricsControllerTest). */
    private Http.Request authedLoadtestRequest() {
        var req = newRequest();
        req.remoteAddress = "127.0.0.1";
        if (req.headers == null) {
            req.headers = new HashMap<>();
        }
        var secret = Play.configuration.getProperty("application.secret");
        req.headers.put("x-loadtest-auth", new Http.Header("x-loadtest-auth", secret));
        return req;
    }

    @Test
    void aRunOnAnInstanceWithNoAdminPasswordIsRefusedBeforeAnyTurnAndSaysWhy() {
        // JF-1397: every turn would be refused 401 password_unset, and the run reported only errorCount.
        AuthFixture.clearAdminPassword();
        var response = POST(authedLoadtestRequest(), "/api/metrics/loadtest", "application/json",
                "{\"concurrency\":1,\"turns\":1,\"ttftMs\":1,\"tokensPerSecond\":200,\"responseTokens\":5}");

        assertEquals(409, response.status.intValue(), getContent(response));
        var body = JsonParser.parseString(getContent(response)).getAsJsonObject();
        assertEquals("password_unset", body.get("code").getAsString());
        assertEquals("No admin password is set on this instance, so the server would refuse every turn of the run"
                + " (401 password_unset). Set the password first: open the web interface, or POST /api/auth/setup.",
                body.get("message").getAsString());
        assertFalse(LoadTestHarness.isRunning(), "the refusal must come before the mock provider starts");
    }

    @Test
    void mockLoadtestRunReportsExactCountsAndPerTurnBuckets() {
        // 1 worker × 2 turns against the mock provider (1 ms TTFT, 5 tokens at
        // 200 tok/s) — small enough to finish fast, multi-turn so the
        // turnBuckets branch engages.
        var body = """
                {"concurrency":1,"turns":2,"ttftMs":1,"tokensPerSecond":200,"responseTokens":5}
                """;
        var response = POST(authedLoadtestRequest(), "/api/metrics/loadtest",
                "application/json", body);
        assertEquals(200, response.status.intValue(),
                "loadtest must accept the mock-mode body; response: " + getContent(response));
        var json = JsonParser.parseString(getContent(response)).getAsJsonObject();

        // Hand-computed: totalRequests = concurrency × turns = 1 × 2. This
        // 200 is itself the regression pin for the promptless-mock-mode 400
        // (validateLoadtestInput rejected the parsePromptsField empty-list
        // default).
        assertEquals("turn", json.get("path").getAsString(), "a run with no path takes the chat page's: " + json);
        assertEquals(2, json.get("totalRequests").getAsInt());
        assertEquals(2, json.get("successCount").getAsInt(), "every turn must succeed: " + json);
        assertEquals(0, json.get("errorCount").getAsInt(), json.toString());

        // Duration aggregates must be internally consistent: min ≤ avg ≤ max,
        // and with one sequential worker the wall clock spans both turns.
        long min = json.get("minPerRequestMs").getAsLong();
        long avg = json.get("avgPerRequestMs").getAsLong();
        long max = json.get("maxPerRequestMs").getAsLong();
        long wall = json.get("wallClockMs").getAsLong();
        assertTrue(min <= avg && avg <= max, "min<=avg<=max violated: " + json);
        assertTrue(wall >= max, "c=1 wall clock must cover the slowest turn: " + json);

        // Per-run averages are always emitted (mock mode included).
        assertTrue(json.get("avgTtftMs").getAsLong() >= 0, json.toString());
        assertTrue(json.get("avgResponseTokens").getAsLong() >= 0, json.toString());
        assertTrue(json.get("avgReasoningTokens").getAsLong() >= 0, json.toString());
        assertTrue(json.get("avgTokensPerSec").getAsDouble() >= 0.0, json.toString());

        // Mock mode: provider/model absence IS the run-mode signal.
        assertFalse(json.has("provider"), "mock run must not echo a provider: " + json);
        assertFalse(json.has("model"), "mock run must not echo a model: " + json);

        // turns=2 → per-turn buckets, ordered by turn position, one successful
        // sample per position (the single worker).
        var buckets = json.getAsJsonArray("turnBuckets");
        assertNotNull(buckets, "multi-turn run must emit turnBuckets: " + json);
        assertEquals(2, buckets.size());
        JsonObject turn1 = buckets.get(0).getAsJsonObject();
        JsonObject turn2 = buckets.get(1).getAsJsonObject();
        assertEquals(1, turn1.get("turn").getAsInt());
        assertEquals(1, turn1.get("count").getAsInt());
        assertEquals(2, turn2.get("turn").getAsInt());
        assertEquals(1, turn2.get("count").getAsInt());
        assertTrue(json.get("clientTtftMeanMs").getAsLong() <= json.get("clientDurationMeanMs").getAsLong(),
                json.toString());

        // JCLAW-1194: the run minted the mock provider's breaker; teardown must not leave it
        // on the dashboard as a row for a provider that no longer exists.
        assertFalse(CircuitBreakers.snapshot().containsKey(LlmResilience.breakerName(LoadTestRunner.LOADTEST_PROVIDER)),
                "mock breaker must be gone after the run: " + CircuitBreakers.snapshot().keySet());
    }

    /**
     * AC1 of JF-211, against this JVM's own server: at the default concurrency and turns, every turn starts with
     * POST /api/chat/turn after its client subscribed to its conversation's stream, nothing goes to /api/chat/stream,
     * and the report carries each turn position's latency and TTFT. Run in-thread rather than through the endpoint so
     * the requests the clients send can be recorded on their way out.
     */
    @Test
    void aDefaultRunStartsEveryTurnThroughChatTurnAndReadsItFromItsConversationStream() throws Exception {
        var sent = Collections.synchronizedList(new ArrayList<String>());
        var recording = HttpFactories.llmSingleShot().newBuilder().addInterceptor(chain -> {
            var request = chain.request();
            var line = request.method() + " " + request.url().encodedPath();
            if (request.body() != null) {
                var body = new Buffer();
                request.body().writeTo(body);
                var json = JsonParser.parseString(body.readUtf8()).getAsJsonObject();
                if (json.has("conversationId")) line += " " + json.get("conversationId").getAsLong();
            }
            sent.add(line);
            return chain.proceed(request);
        }).build();
        var req = new LoadTestRunner.Request(10, 5, false, new LoadTestHarness.Scenario(1, 200, 5),
                false, false, null, null, null, List.of(), null, LoadTestRunner.Path.TURN);

        var result = HttpFactories.callWith(recording, () -> {
            try {
                return LoadTestRunner.run(req);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });

        assertEquals(LoadTestRunner.Path.TURN, result.path());
        assertEquals(50, result.totalRequests(), result::toString);
        assertEquals(50, result.successCount(), result::toString);
        assertEquals(0, result.errorCount(), result::toString);
        // Each turn starts once its conversation is idle, so none queues behind the turn before it.
        assertEquals(0, result.queuedCount(), result::toString);
        var buckets = result.turnBuckets();
        assertNotNull(buckets, result::toString);
        assertEquals(List.of(1, 2, 3, 4, 5), buckets.stream().map(LoadTestRunner.TurnBucket::turn).toList());
        for (var bucket : buckets) {
            assertEquals(10, bucket.count(), bucket::toString);
            assertEquals(10, bucket.ttftCount(), bucket::toString);
            assertTrue(bucket.ttftMeanMs() <= bucket.durationMeanMs(), bucket::toString);
        }
        // The server's segments cover the same turns the clients timed, each worker's last one included.
        for (var segment : List.of("prologue", "ttft", "stream_body", "terminal_tail")) {
            assertEquals(50, segmentCount(result, segment), segment + " in " + result.serverSegments());
        }

        var lines = List.copyOf(sent);
        assertFalse(lines.stream().anyMatch(l -> l.contains("/api/chat/stream")), lines::toString);
        var byConversation = new TreeMap<Long, List<String>>();
        for (var line : lines) {
            var id = NUMBER.matcher(line);
            assertTrue(id.find(), line);
            var requests = byConversation.computeIfAbsent(Long.parseLong(id.group()), _ -> new ArrayList<>());
            // A conversation still busy is asked again, as often as timing makes it.
            if (line.endsWith("/queue") && !requests.isEmpty() && requests.getLast().equals(line)) continue;
            requests.add(line);
        }
        // Ten workers' conversations, then the warmup's: each turn after an idle check, the first after subscribing.
        assertEquals(11, byConversation.size(), byConversation::toString);
        var ids = List.copyOf(byConversation.keySet());
        IntStream.range(0, ids.size()).forEach(i -> {
            long id = ids.get(i);
            var expected = new ArrayList<String>();
            IntStream.range(0, i < 10 ? 5 : 1).forEach(t -> {
                expected.add("GET /api/conversations/" + id + "/queue");
                if (t == 0) expected.add("GET /api/conversations/" + id + "/stream");
                expected.add("POST /api/chat/turn " + id);
            });
            assertEquals(expected, byConversation.get(id));
        });
    }

    @Test
    void aStreamPathRunReportsItsPathAndCounts() {
        var body = """
                {"concurrency":2,"turns":2,"ttftMs":1,"tokensPerSecond":200,"responseTokens":5,"path":"stream"}
                """;
        var response = POST(authedLoadtestRequest(), "/api/metrics/loadtest", "application/json", body);
        assertEquals(200, response.status.intValue(), getContent(response));
        var json = JsonParser.parseString(getContent(response)).getAsJsonObject();

        assertEquals("stream", json.get("path").getAsString(), json.toString());
        assertEquals(4, json.get("totalRequests").getAsInt(), json.toString());
        assertEquals(4, json.get("successCount").getAsInt(), json.toString());
        assertEquals(0, json.get("queuedCount").getAsInt(), json.toString());
        assertFalse(json.has("baseline"), json.toString());
        assertFalse(json.has("subscriberCost"), json.toString());
        assertFalse(json.has("compareOrder"), json.toString());
    }

    /**
     * AC2 of JF-211: one run on each path at the same settings, the stream run as the baseline without a subscriber,
     * and the cost of a subscriber reported measure by measure from the two runs' own figures. Two compares in a row
     * run their paths in opposite orders, so neither path always inherits the other's warm JVM.
     */
    @Test
    void aCompareRunReportsTheSubscriberCostAgainstTheRunWithNoSubscriber() {
        var first = compare();
        var second = compare();

        var orders = List.of(paths(first.getAsJsonArray("compareOrder")), paths(second.getAsJsonArray("compareOrder")));
        assertTrue(orders.equals(List.of(List.of("stream", "turn"), List.of("turn", "stream")))
                || orders.equals(List.of(List.of("turn", "stream"), List.of("stream", "turn"))), orders::toString);
    }

    private JsonObject compare() {
        var body = """
                {"concurrency":2,"turns":2,"ttftMs":1,"tokensPerSecond":200,"responseTokens":5,"path":"compare"}
                """;
        var response = POST(authedLoadtestRequest(), "/api/metrics/loadtest", "application/json", body);
        assertEquals(200, response.status.intValue(), getContent(response));
        var json = JsonParser.parseString(getContent(response)).getAsJsonObject();
        var baseline = json.getAsJsonObject("baseline");

        // Each run reports the path it ran on, so these name what each run did.
        assertEquals("turn", json.get("path").getAsString(), json.toString());
        assertEquals("stream", baseline.get("path").getAsString(), json.toString());
        assertEquals(Set.of(), LoadtestFailingProviderTest.fieldsOutsideTheSchema(json));
        assertEquals(4, json.get("successCount").getAsInt(), json.toString());
        assertEquals(4, baseline.get("successCount").getAsInt(), json.toString());
        assertEquals(0, json.get("queuedCount").getAsInt(), json.toString());
        assertEquals(0, baseline.get("queuedCount").getAsInt(), json.toString());
        // Each run's segments cover the turns it timed, so the two means compare the same turns.
        for (var run : List.of(json, baseline)) {
            for (var segment : List.of("prologue", "terminal_tail")) {
                assertEquals(4, segmentCountIn(run, segment), segment + " in " + run);
            }
        }

        var costs = json.getAsJsonArray("subscriberCost");
        var ttft = costs.get(0).getAsJsonObject();
        var duration = costs.get(1).getAsJsonObject();
        assertEquals("client.ttft", ttft.get("measure").getAsString());
        assertEquals(baseline.get("clientTtftMeanMs").getAsLong(), ttft.get("withoutSubscriberMs").getAsLong());
        assertEquals(json.get("clientTtftMeanMs").getAsLong(), ttft.get("withSubscriberMs").getAsLong());
        assertEquals("client.duration", duration.get("measure").getAsString());
        assertEquals(baseline.get("clientDurationMeanMs").getAsLong(), duration.get("withoutSubscriberMs").getAsLong());
        assertEquals(json.get("clientDurationMeanMs").getAsLong(), duration.get("withSubscriberMs").getAsLong());
        for (var element : costs) {
            var cost = element.getAsJsonObject();
            assertEquals(cost.get("withSubscriberMs").getAsLong() - cost.get("withoutSubscriberMs").getAsLong(),
                    cost.get("costMs").getAsLong(), cost.toString());
        }
        // Each server measure is the two runs' own segment means.
        var server = costs.asList().stream().skip(2).map(e -> e.getAsJsonObject()).toList();
        assertFalse(server.isEmpty(), json.toString());
        for (var cost : server) {
            var segment = cost.get("measure").getAsString().substring("server.".length());
            assertEquals(segmentMean(baseline, segment), cost.get("withoutSubscriberMs").getAsLong(), cost.toString());
            assertEquals(segmentMean(json, segment), cost.get("withSubscriberMs").getAsLong(), cost.toString());
        }
        return json;
    }

    private static long segmentCount(LoadTestRunner.Result result, String segment) {
        return result.serverSegments().stream().filter(s -> s.segment().equals(segment))
                .mapToLong(LoadTestRunner.SegmentBreakdown::count).findFirst().orElseThrow();
    }

    private static long segmentCountIn(JsonObject run, String segment) {
        for (var element : run.getAsJsonArray("serverSegments")) {
            var s = element.getAsJsonObject();
            if (segment.equals(s.get("segment").getAsString())) return s.get("count").getAsLong();
        }
        throw new AssertionError("no segment " + segment + " in " + run);
    }

    private static List<String> paths(JsonArray order) {
        return order.asList().stream().map(e -> e.getAsString()).toList();
    }

    private static long segmentMean(JsonObject run, String segment) {
        for (var element : run.getAsJsonArray("serverSegments")) {
            var s = element.getAsJsonObject();
            if (segment.equals(s.get("segment").getAsString())) return s.get("meanMs").getAsLong();
        }
        throw new AssertionError("no segment " + segment + " in " + run);
    }

    @Test
    void cleaningTheLoadtestDataClosesTheStreamOpenOnALoadtestConversationAndForgetsIt() throws Exception {
        var run = POST(authedLoadtestRequest(), "/api/metrics/loadtest", "application/json", """
                {"concurrency":1,"turns":1,"ttftMs":1,"tokensPerSecond":200,"responseTokens":5}
                """);
        assertEquals(200, run.status.intValue(), "test precondition: a run provisions the harness agent: " + getContent(run));
        long conversation = Tx.run(() -> {
            var row = new Conversation();
            row.agent = Agent.findByName(LoadTestRunner.LOADTEST_AGENT_NAME);
            row.channelType = "web";
            row.peerId = "loadtest";
            row.save();
            return row.id;
        });
        var sink = new ConversationTurnStreamTest.RecordingSink();
        var unsubscribe = ConversationTurnStream.subscribe(conversation, null, sink);
        var turn = ConversationTurnStream.begin(conversation, ConversationTurnStreamTest.generation());
        try {
            var response = DELETE(authedLoadtestRequest(), "/api/metrics/loadtest/data");

            assertEquals(200, response.status.intValue(), getContent(response));
            assertNull(Tx.run(() -> ConversationService.findById(conversation)), "test precondition: the cleanup deleted it");
            assertTrue(sink.closed.await(5, TimeUnit.SECONDS), "the stream closed");
            assertFalse(turn.isOpen(), "its turn ended");
            assertFalse(ConversationTurnStream.holdsState(conversation), "and the conversation holds no state");
        } finally {
            unsubscribe.run();
            turn.end("{\"type\":\"complete\",\"content\":\"done\"}".getBytes(StandardCharsets.UTF_8));
        }
    }

    @Test
    void aLoadtestRequestGivesBackEveryPooledConnectionItTook() throws SQLException {
        var pool = DB.getDataSource().unwrap(HikariDataSource.class).getHikariPoolMXBean();
        int before = pool.getActiveConnections();
        // A cold cache makes the request read the database before the run starts, so the request holds a connection
        // of its own while the run opens its transactions.
        ConfigService.clearCache();

        var response = POST(authedLoadtestRequest(), "/api/metrics/loadtest", "application/json", """
                {"concurrency":1,"turns":1,"ttftMs":1,"tokensPerSecond":200,"responseTokens":5}
                """);

        assertEquals(200, response.status.intValue(), getContent(response));
        // The run's own requests to the chat routes may still be closing their transactions.
        AwaitFixture.await().atMost(Duration.ofSeconds(5)).untilAsserted(() ->
                assertEquals(before, pool.getActiveConnections(), "connections still checked out"));
    }

    @Test
    void teardownAndCleanForgetTheMockBreakerAndOnlyThat() {
        var mock = LlmResilience.breakerName(LoadTestRunner.LOADTEST_PROVIDER);
        var real = LlmResilience.breakerName("jclaw1194-real");
        try {
            LlmResilience.breakerFor(LoadTestRunner.LOADTEST_PROVIDER);
            LlmResilience.breakerFor("jclaw1194-real");
            LoadTestRunner.disable();
            assertFalse(CircuitBreakers.snapshot().containsKey(mock), "disable() must forget the mock breaker");
            assertTrue(CircuitBreakers.snapshot().containsKey(real), "a real provider's breaker is not the harness's to drop");

            // The --clean recovery path, for a run the server died partway through.
            LlmResilience.breakerFor(LoadTestRunner.LOADTEST_PROVIDER);
            var response = DELETE(authedLoadtestRequest(), "/api/metrics/loadtest/data");
            assertEquals(200, response.status.intValue(), getContent(response));
            assertFalse(CircuitBreakers.snapshot().containsKey(mock), "--clean must forget the mock breaker");
            assertTrue(CircuitBreakers.snapshot().containsKey(real));
        } finally {
            CircuitBreakers.remove(real);
            CircuitBreakers.remove(mock);
        }
    }

    /**
     * Regression for the CI-only "Address already in use" 500: when the
     * configured mock port is held by another process (a second JClaw on the
     * Jenkins host, a parallel build), the harness must fall back to an
     * ephemeral port instead of failing the loadtest — every consumer reads
     * the actual port back via {@link LoadTestHarness#port()}. Lives in this
     * class (not a unit test) so it shares a lane with the run test above:
     * both mutate the JVM-global harness singleton.
     */
    @Test
    void harnessFallsBackToAnEphemeralPortWhenTheConfiguredOneIsTaken() throws Exception {
        LoadTestHarness.stop();
        try (var squatter = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            int taken = squatter.getLocalPort();
            int bound = LoadTestHarness.start(taken);
            try {
                assertTrue(LoadTestHarness.isRunning(), "harness must come up despite the squat");
                assertNotEquals(taken, bound, "harness must not report the squatted port");
                assertEquals(bound, LoadTestHarness.port(), "port() must expose the actual bound port");
            } finally {
                LoadTestHarness.stop();
            }
        }
    }
}
