import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import controllers.ApiMetricsController;
import llm.LlmResilience;
import llm.ProviderRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.Play;
import play.mvc.Http;
import play.test.FunctionalTest;
import services.ConfigService;
import services.LatencyMetricRecorder;
import services.LoadTestRunner;
import services.OperatorAlerts;
import services.Tx;
import utils.CircuitBreakers;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A load test against a provider that answers 500 (JF-1450), or that refuses connections (JF-1453), through POST
 * /api/metrics/loadtest and this JVM's own chat routes, with the provider stood in for by a local HTTP server. At the default breaker settings the provider's
 * failures open its breaker within the first turns, so the turns after are refused without a call: the run reports the
 * first failure the provider answered, the provider's status in it, which turn it was, and how many turns ended on the
 * breaker's refusal instead. Only a run no turn of which reached the provider reports a refusal as its first failure.
 */
class LoadtestFailingProviderTest extends FunctionalTest {

    private static final String MODEL = "jf1450-model";
    private static final String OUTAGE = "{\"error\":{\"message\":\"jf1450 simulated outage\"}}";
    private static final String REPLY = "{\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\","
            + "\"content\":\"Blue light scatters most.\"},\"finish_reason\":\"stop\"}],"
            + "\"usage\":{\"prompt_tokens\":12,\"completion_tokens\":5,\"total_tokens\":17}}";

    private final AtomicInteger calls = new AtomicInteger();
    /** The first call, counted from 0, that the provider answers 500; every call after it too. */
    private volatile int failsFrom;
    private HttpServer llmServer;
    private String provider;

    @BeforeEach
    void setUp() throws IOException {
        AuthFixture.seedAdminPassword("loadtest-pw");
        provider = "jf1450-" + UUID.randomUUID().toString().substring(0, 8);
        // A real port: the turns run on the server's threads, where an HttpFactories binding does not reach.
        llmServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        llmServer.createContext("/chat/completions", this::answer);
        llmServer.start();
        pointProviderAt("http://127.0.0.1:" + llmServer.getAddress().getPort());
    }

    private void pointProviderAt(String baseUrl) {
        Tx.run(() -> {
            ConfigService.set("provider." + provider + ".baseUrl", baseUrl);
            ConfigService.set("provider." + provider + ".apiKey", "sk-test");
            ConfigService.set("provider." + provider + ".models",
                    "[{\"id\":\"" + MODEL + "\",\"name\":\"JF-1450\",\"contextWindow\":100000,\"maxTokens\":4096}]");
            return null;
        });
        // refresh() returns at once while another thread's refresh runs, and that one may predate this commit.
        AwaitFixture.await().untilAsserted(() -> {
            ProviderRegistry.refresh();
            var registered = ProviderRegistry.get(provider);
            assertNotNull(registered, "test precondition: the stub provider must register");
            assertEquals(baseUrl, registered.config().baseUrl(), "test precondition: the provider's address");
        });
    }

    @AfterEach
    void tearDown() {
        llmServer.stop(0);
        Tx.run(() -> {
            for (var suffix : new String[] {".baseUrl", ".apiKey", ".models"}) {
                ConfigService.delete("provider." + provider + suffix);
            }
            return null;
        });
        ProviderRegistry.refresh();
        var breaker = LlmResilience.breakerName(provider);
        CircuitBreakers.remove(breaker);
        // The trip may have announced an outage, which would outlive the provider.
        OperatorAlerts.onBreakerForgotten(breaker);
        LoadTestRunner.cleanupConversations();
        LatencyMetricRecorder.clear();
        AuthFixture.clearAdminPassword();
    }

    @Test
    void aProviderFailingFromTheWarmupOnIsReportedFromTheWarmupWithItsStatusAndTheRefusedTurnsCounted() {
        failsFrom = 0;

        var run = loadtest();

        assertEquals(0, run.get("successCount").getAsInt(), run.toString());
        assertEquals(3, run.get("errorCount").getAsInt(), run.toString());
        assertEquals(provider + " failed: HTTP 500: " + OUTAGE, run.get("firstFailure").getAsString());
        assertEquals("the warmup turn", run.get("firstFailureIn").getAsString());
        // The warmup's call and its retry, then the first measured turn's call, open the breaker at its third
        // failure: that turn's retry and both later turns are refused, and no call of theirs reaches the provider.
        assertEquals(3, run.get("breakerRefusedCount").getAsInt(), run.toString());
        assertEquals(3, calls.get());
    }

    @Test
    void aProviderFailingOnlyOnMeasuredTurnsIsReportedFromTheFirstMeasuredTurnWithItsStatus() {
        failsFrom = 1;

        var run = loadtest();

        assertEquals(0, run.get("successCount").getAsInt(), run.toString());
        assertEquals(3, run.get("errorCount").getAsInt(), run.toString());
        assertEquals(provider + " failed: HTTP 500: " + OUTAGE, run.get("firstFailure").getAsString());
        assertEquals("measured turn 1", run.get("firstFailureIn").getAsString());
        // The first measured turn's call and its retry open the breaker on its failure rate (2 of 3 calls), so the
        // two later turns are refused without a call.
        assertEquals(2, run.get("breakerRefusedCount").getAsInt(), run.toString());
        assertEquals(3, calls.get());
    }

    @Test
    void aProviderIsolatedByHandIsReportedAsRefusedWhenNoTurnReachedIt() {
        failsFrom = 0;
        LlmResilience.breakerFor(provider).trip();

        var run = loadtest();

        assertEquals(3, run.get("errorCount").getAsInt(), run.toString());
        assertEquals(provider + " was not called: it is isolated by hand", run.get("firstFailure").getAsString());
        assertEquals("the warmup turn", run.get("firstFailureIn").getAsString());
        assertEquals(3, run.get("breakerRefusedCount").getAsInt(), run.toString());
        assertEquals(0, calls.get());
    }

    @Test
    void aProviderRefusingConnectionsIsReportedFromTheWarmupAsNotReachedNamingTheProvider() {
        var closedPort = LoadtestUnreachableProviderTest.CLOSED_PORT;
        pointProviderAt("http://127.0.0.1:" + closedPort);

        var run = loadtest();

        assertEquals(0, run.get("successCount").getAsInt(), run.toString());
        assertEquals(3, run.get("errorCount").getAsInt(), run.toString());
        assertEquals(provider + " could not be reached: Failed to connect to /127.0.0.1:" + closedPort + ": "
                + LoadtestUnreachableProviderTest.refusalAt(closedPort), run.get("firstFailure").getAsString());
        assertEquals("the warmup turn", run.get("firstFailureIn").getAsString());
        // The warmup's call and the first two measured turns' open the breaker at its third failure.
        assertEquals(1, run.get("breakerRefusedCount").getAsInt(), run.toString());
    }

    @Test
    void theSchemaNamesEveryFieldARunWithAToolReports() {
        failsFrom = Integer.MAX_VALUE;

        var run = loadtest(",\"toolAgent\":true");

        assertEquals(0, run.get("toolInvocations").getAsLong(), "the stub model calls no tool: " + run);
        assertEquals(Set.of(), fieldsOutsideTheSchema(run));
    }

    /** What {@code run} holds that {@link ApiMetricsController.LoadtestResponse}, the schema of the route, does not. */
    static Set<String> fieldsOutsideTheSchema(JsonObject run) {
        var fields = new TreeSet<>(run.keySet());
        for (var named : ApiMetricsController.LoadtestResponse.class.getRecordComponents()) fields.remove(named.getName());
        return fields;
    }

    private JsonObject loadtest() {
        return loadtest("");
    }

    /** One worker of three turns, after the run's warmup turn, on the stub provider. */
    private JsonObject loadtest(String moreFields) {
        var response = POST(authedLoadtestRequest(), "/api/metrics/loadtest", "application/json",
                "{\"concurrency\":1,\"turns\":3,\"provider\":\"" + provider + "\",\"model\":\"" + MODEL + "\"" + moreFields + "}");
        assertEquals(200, response.status.intValue(), getContent(response));
        var run = JsonParser.parseString(getContent(response)).getAsJsonObject();
        assertEquals(3, run.get("totalRequests").getAsInt(), run.toString());
        return run;
    }

    /** Loopback origin + X-Loadtest-Auth carrying application.secret, as ApiMetricsControllerLoadtestRunTest sends. */
    private Http.Request authedLoadtestRequest() {
        var req = newRequest();
        req.remoteAddress = "127.0.0.1";
        if (req.headers == null) req.headers = new HashMap<>();
        var secret = Play.configuration.getProperty("application.secret");
        req.headers.put("x-loadtest-auth", new Http.Header("x-loadtest-auth", secret));
        return req;
    }

    private void answer(HttpExchange exchange) throws IOException {
        exchange.getRequestBody().readAllBytes();
        if (calls.getAndIncrement() < failsFrom) {
            LlmReplyFixture.send(exchange, REPLY);
            return;
        }
        var body = OUTAGE.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(500, body.length);
        exchange.getResponseBody().write(body);
        exchange.close();
    }
}
