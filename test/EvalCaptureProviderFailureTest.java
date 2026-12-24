import com.sun.net.httpserver.HttpServer;
import llm.LlmResilience;
import llm.ProviderRegistry;
import models.Agent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import services.AgentService;
import services.ConfigService;
import services.Tx;
import services.evals.EvalCapture;
import services.evals.EvalCase;
import services.evals.EvalCheck;
import services.evals.EvalReport;
import services.evals.EvalRunner;
import services.evals.EvalScorer;
import services.evals.EvalSuite;
import utils.CircuitBreakers;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;

/**
 * A capture through the real turn ({@link EvalCapture#run(EvalSuite, Agent, int)}) records a case whose model call
 * failed outright as errored, with the provider's error, so the sweep reads it as unmeasured rather than scoring the
 * provider-error apology as the agent's answer; a case the model answers is recorded with that answer.
 */
class EvalCaptureProviderFailureTest extends UnitTest {

    private static final String MODEL = "eval-model";
    private static final String REJECTION = "{\"error\":{\"message\":\"bad request\"}}";
    private static final String ANSWER = """
            {"choices":[{"index":0,"message":{"role":"assistant","content":"It is 11:04."},"finish_reason":"stop"}],
             "usage":{"prompt_tokens":10,"completion_tokens":5,"total_tokens":15}}""";

    private volatile boolean rejects;
    private HttpServer server;
    private String provider;
    private Long agentId;

    @BeforeEach
    void setUp() throws Exception {
        provider = "jf1446-eval-" + UUID.randomUUID().toString().substring(0, 8);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat/completions", exchange -> {
            exchange.getRequestBody().readAllBytes();
            if (rejects) {
                var body = REJECTION.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(400, body.length);
                exchange.getResponseBody().write(body);
                exchange.close();
            } else {
                LlmReplyFixture.send(exchange, ANSWER);
            }
        });
        server.start();
        ConfigService.set("provider." + provider + ".baseUrl", "http://127.0.0.1:" + server.getAddress().getPort());
        ConfigService.set("provider." + provider + ".apiKey", "sk-test");
        ConfigService.set("provider." + provider + ".models",
                "[{\"id\":\"" + MODEL + "\",\"name\":\"Eval\",\"contextWindow\":64000,\"maxTokens\":4096}]");
        // A refresh another thread is already running returns at once, before this one's keys are read.
        AwaitFixture.await().untilAsserted(() -> {
            ProviderRegistry.refresh();
            assertNotNull(ProviderRegistry.get(provider), "test precondition: the stub provider must register");
        });
        agentId = Tx.run(() -> {
            var agent = AgentService.create(provider + "-agent", provider, MODEL);
            agent.memoryAutocaptureEnabled = false;
            agent.save();
            return agent.id;
        });
    }

    @AfterEach
    void tearDown() {
        if (server != null) server.stop(0);
        for (var key : new String[] {".baseUrl", ".apiKey", ".models"}) {
            ConfigService.delete("provider." + provider + key);
        }
        CircuitBreakers.remove(LlmResilience.breakerName(provider));
        ProviderRegistry.refresh();
    }

    @Test
    void aCaseWhoseModelCallFailsIsRecordedAsErroredWithTheProvidersError() {
        rejects = true;

        var response = capture();

        var error = "llm.LlmProvider$LlmException$ClientError: HTTP 400: " + REJECTION;
        assertEquals(error, response.error());
        assertEquals("", response.output());
        var result = EvalRunner.run(suite(), _ -> response).results().getFirst();
        assertTrue(result.errored(), result::toString);
        assertFalse(result.passed(), result::toString);
        assertEquals(List.of(error), result.failures());
    }

    @Test
    void aCaseTheModelAnswersIsRecordedWithItsAnswer() {
        var response = capture();

        assertNull(response.error(), response::toString);
        assertEquals("It is 11:04.", response.output());
        var result = EvalRunner.run(suite(), _ -> response).results().getFirst();
        assertEquals(new EvalReport.CaseResult("clock", true, List.of(), result.latencyMs(), result.llmCalls(), false),
                result);
    }

    private EvalScorer.Response capture() {
        var agent = Tx.run(() -> (Agent) Agent.findById(agentId));
        return EvalCapture.run(suite(), agent, 1).responses().get("clock");
    }

    private static EvalSuite suite() {
        return new EvalSuite("jf1446-fixture", "fixture", List.of(new EvalCase("clock", "what time is it?",
                "the clock", List.of(EvalCheck.of(EvalCheck.Kind.CONTAINS_ALL, List.of("11:04"))))));
    }
}
