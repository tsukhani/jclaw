import agents.AgentRunner;
import agents.DangerousActionGate;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpServer;
import llm.ProviderRegistry;
import mcp.McpGrants;
import models.Agent;
import models.AgentToolConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import services.AgentService;
import services.ConfigService;
import services.Tx;
import services.evals.EvalCapture;
import services.evals.EvalCase;
import services.evals.EvalScorer;
import services.evals.EvalSuite;
import utils.CircuitBreakers;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.stream.StreamSupport;

/**
 * JF-1690: {@code exec} is offered only on the operator's turns (JF-1058), and a capture is nobody's, so a suite that
 * asked for the shell was granted it and never offered it. The eval agent now gets it on a capture's turn, and nothing
 * else that rule withholds; no other agent and no other turn of the eval agent does.
 */
class EvalCaptureShellTest extends UnitTest {

    private static final String DONE = """
            {"choices":[{"index":0,"message":{"role":"assistant","content":"done"},"finish_reason":"stop"}],
             "usage":{"prompt_tokens":10,"completion_tokens":5}}""";
    private static final String RUN_ECHO = """
            {"choices":[{"index":0,"message":{"role":"assistant","content":null,"tool_calls":[
               {"id":"call_1","type":"function","function":{"name":"exec","arguments":"{\\"command\\":\\"echo jf1690\\"}"}}]},
              "finish_reason":"tool_calls"}],
             "usage":{"prompt_tokens":10,"completion_tokens":5}}""";

    // Own provider name: breakers and the provider cache are process-global, keyed by name.
    private final String provider = "jf1690-" + UUID.randomUUID().toString().substring(0, 8);
    private final List<List<String>> offered = Collections.synchronizedList(new ArrayList<>());
    private HttpServer llmServer;
    private Long agentId;
    private String policyBefore;

    @BeforeEach
    void setup() throws Exception {
        ToolRegistryFixture.canonicalForTest();
        ShellSandboxDefaults.resetUnconfined();
        llmServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        llmServer.createContext("/chat/completions", exchange -> {
            var body = JsonParser.parseString(new String(exchange.getRequestBody().readAllBytes(),
                    StandardCharsets.UTF_8)).getAsJsonObject();
            offered.add(toolNames(body));
            LlmReplyFixture.send(exchange, answersATool(body) ? DONE : RUN_ECHO);
        });
        llmServer.start();
        Tx.run(() -> {
            policyBefore = ConfigService.get(DangerousActionGate.CFG_OFF_CHANNEL_POLICY);
            ConfigService.delete(DangerousActionGate.CFG_OFF_CHANNEL_POLICY);
            ConfigService.set("provider." + provider + ".baseUrl",
                    "http://127.0.0.1:" + llmServer.getAddress().getPort());
            ConfigService.set("provider." + provider + ".apiKey", "sk-test");
            ConfigService.set("provider." + provider + ".models",
                    "[{\"id\":\"agent-model\",\"name\":\"Agent\",\"contextWindow\":64000,\"maxTokens\":4096}]");
        });
        ProviderRegistry.refresh();
    }

    @AfterEach
    void teardown() {
        llmServer.stop(0);
        CircuitBreakers.remove(provider);
        Tx.run(() -> {
            if (agentId != null) {
                Agent agent = Agent.findById(agentId);
                AgentToolConfig.delete("agent = ?1", agent);
                agent.delete();
            }
            for (var suffix : List.of("baseUrl", "apiKey", "models")) {
                ConfigService.delete("provider." + provider + "." + suffix);
            }
            if (policyBefore == null) ConfigService.delete(DangerousActionGate.CFG_OFF_CHANNEL_POLICY);
            else ConfigService.set(DangerousActionGate.CFG_OFF_CHANNEL_POLICY, policyBefore);
        });
        ProviderRegistry.refresh();
        ShellSandboxDefaults.reset();
        ToolRegistryFixture.release();
    }

    @Test
    void aSuiteThatAsksForTheShellRunsItsCommand() {
        var response = capture(evalAgent(), "exec", "datetime");

        assertEquals(List.of("datetime", "exec"), offered.getFirst());
        var result = JsonParser.parseString(response.toolResults().get("exec").getFirst()).getAsJsonObject();
        assertEquals(0, result.get("exitCode").getAsInt(), result.toString());
        assertEquals("jf1690", result.get("output").getAsString().strip(), result.toString());
    }

    @Test
    void aSuiteThatDoesNotAskForTheShellIsNotOfferedIt() {
        var response = capture(evalAgent(), "datetime");

        assertEquals(List.of("datetime"), offered.getFirst());
        assertEquals(List.of(), response.toolsCalled(), "the guessed call did not run");
    }

    @Test
    void theApprovalPolicyStillRefusesTheShellWhenTheOperatorSetItToDeny() {
        Tx.run(() -> ConfigService.set(DangerousActionGate.CFG_OFF_CHANNEL_POLICY, "deny"));

        var response = capture(evalAgent(), "exec");

        assertEquals(DangerousActionGate.abortResult("exec"), response.toolResults().get("exec").getFirst());
    }

    @Test
    void anotherAgentsCaptureIsNotOfferedTheShellItWasGranted() {
        var agent = Tx.run(() -> {
            var a = AgentService.create(provider + "-agent", provider, "agent-model");
            grantShell(a);
            return a;
        });
        agentId = agent.id;

        var response = capture(agent, "exec");

        assertFalse(offered.getFirst().contains("exec"), offered.getFirst().toString());
        assertEquals(List.of(), response.toolsCalled(), "the guessed call did not run");
    }

    @Test
    void aTurnOfTheEvalAgentOutsideACaptureIsNotOfferedTheShell() {
        var agent = evalAgent();
        Tx.run(() -> grantShell((Agent) Agent.findById(agent.id)));

        AgentRunner.runForTask(agent, "say hello", new AgentExecutionSinkTest.Recorder());

        assertEquals(List.of(), offered.getFirst());
    }

    private Agent evalAgent() {
        var agent = Tx.run(() -> EvalCapture.provision(provider, "agent-model"));
        agentId = agent.id;
        return agent;
    }

    private static void grantShell(Agent agent) {
        var grant = McpGrants.newRow(agent, "exec");
        grant.enabled = true;
        grant.save();
    }

    private static EvalScorer.Response capture(Agent agent, String... tools) {
        var suite = new EvalSuite("jf1690-fixture", "fixture", List.of(tools),
                List.of(new EvalCase("case", "say hello", "rubric", List.of())));
        var response = EvalCapture.run(suite, agent, 1).responses().get("case");
        assertNull(response.error(), "the case ran: " + response.error());
        return response;
    }

    private static boolean answersATool(JsonObject body) {
        return StreamSupport.stream(body.getAsJsonArray("messages").spliterator(), false)
                .anyMatch(m -> "tool".equals(m.getAsJsonObject().get("role").getAsString()));
    }

    private static List<String> toolNames(JsonObject body) {
        if (!body.has("tools")) return List.of();
        return StreamSupport.stream(body.getAsJsonArray("tools").spliterator(), false)
                .map(t -> t.getAsJsonObject().getAsJsonObject("function").get("name").getAsString()).sorted().toList();
    }
}
