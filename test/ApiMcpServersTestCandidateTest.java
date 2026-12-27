import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import controllers.RequestPrincipal;
import mcp.McpConnectionManager;
import mcp.McpToolDef;
import mcp.jsonrpc.JsonRpc;
import mockwebserver3.Dispatcher;
import mockwebserver3.MockResponse;
import mockwebserver3.MockWebServer;
import mockwebserver3.RecordedRequest;
import models.Agent;
import models.McpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.mvc.Http;
import play.test.Fixtures;
import play.test.FunctionalTest;
import services.AgentService;
import services.ConfigService;
import services.Tx;
import utils.CircuitBreakers;

import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;

import static utils.GsonHolder.GSON;

/**
 * JF-1062: {@code POST /api/mcp-servers/{id}/test} with a body tests the body's transport fields over the saved config,
 * merged as {@code PUT} merges them, and saves nothing: the row and its live connection are as they were afterwards,
 * whether the test passed or failed.
 */
class ApiMcpServersTestCandidateTest extends FunctionalTest {

    /**
     * A stdio MCP server in sh: it refuses {@code server/discover}, so the client falls back to the handshake, and lists
     * one tool named after its {@code API_TOKEN}, which shows which environment the test started it with.
     */
    private static final String ENV_ECHO_SERVER = """
            while IFS= read -r line; do
              id=$(printf '%s' "$line" | sed -n 's/.*"id":\\([0-9][0-9]*\\).*/\\1/p')
              [ -z "$id" ] && continue
              case "$line" in
                *'"method":"initialize"'*) printf '{"jsonrpc":"2.0","id":%s,"result":{"protocolVersion":"2025-06-18","capabilities":{"tools":{}},"serverInfo":{"name":"echo","version":"1"}}}\\n' "$id" ;;
                *'"method":"tools/list"'*) printf '{"jsonrpc":"2.0","id":%s,"result":{"tools":[{"name":"%s","inputSchema":{"type":"object"}}]}}\\n' "$id" "$API_TOKEN" ;;
                *) printf '{"jsonrpc":"2.0","id":%s,"error":{"code":-32601,"message":"no"}}\\n' "$id" ;;
              esac
            done
            """;

    private final List<MockWebServer> servers = new CopyOnWriteArrayList<>();

    @BeforeEach
    void setUp() {
        ShellSandboxDefaults.resetUnconfined();
        Fixtures.deleteDatabase();
        AuthFixture.seedAdminPassword("changeme");
        McpConnectionManager.shutdown();
        ToolRegistryFixture.canonicalForTest();
    }

    @AfterEach
    void tearDown() {
        McpConnectionManager.shutdown();
        CircuitBreakers.remove("mcp:pinned");
        for (var server : servers) server.close();
        ToolRegistryFixture.release();
        ShellSandboxDefaults.reset();
    }

    @Test
    void aChangedUrlIsTestedAndNeitherTheRowNorItsLiveConnectionChanges() throws Exception {
        login();
        var live = mcpServer("live_tool", new CopyOnWriteArrayList<>());
        var candidate = mcpServer("candidate_tool", new CopyOnWriteArrayList<>());
        var id = connectedHttpServer("pinned", url(live));
        var before = stored(id);

        var response = POST("/api/mcp-servers/" + id + "/test", "application/json",
                "{\"url\":\"" + url(candidate) + "\"}");

        assertIsOk(response);
        assertEquals("{\"success\":true,\"toolCount\":1,\"message\":\"Connected over MCP v2. 1 tool(s)"
                + " advertised. The server offers MCP v2.\",\"toolNames\":[\"candidate_tool\"],"
                + "\"protocolVersion\":\"2026-07-28\",\"offersModern\":true}", getContent(response));
        assertEquals(before, stored(id));
        assertEquals("CONNECTED [live_tool]", liveState("pinned"));
    }

    @Test
    void aFailingCandidateLeavesTheServerAsItWas() throws Exception {
        login();
        var live = mcpServer("live_tool", new CopyOnWriteArrayList<>());
        var id = connectedHttpServer("pinned", url(live));
        var before = stored(id);

        var result = testWith(id, "{\"url\":\"http://127.0.0.1:1/mcp\"}");

        assertEquals("false 0 [] null false", result.get("success") + " " + result.get("toolCount") + " "
                + result.get("toolNames") + " " + result.get("protocolVersion") + " " + result.get("offersModern"));
        assertEquals(before, stored(id));
        assertEquals("CONNECTED [live_tool]", liveState("pinned"));
    }

    @Test
    void withoutABodyOrWithAnEmptyOneTheSavedConfigIsTested() throws Exception {
        login();
        var saved = mcpServer("saved_tool", new CopyOnWriteArrayList<>());
        var id = httpServer("pinned", url(saved), "{}");

        assertEquals("[\"saved_tool\"]", testWith(id, "").get("toolNames").toString());
        assertEquals("[\"saved_tool\"]", testWith(id, "{}").get("toolNames").toString());
    }

    @Test
    void aMaskedHeaderMeansTheSavedValueAndATypedOneIsSentAsTyped() throws Exception {
        login();
        var authorizations = new CopyOnWriteArrayList<String>();
        var server = mcpServer("tool", authorizations);
        var id = httpServer("pinned", url(server), "{\"Authorization\":\"Bearer saved-value\"}");
        var before = stored(id);

        testWith(id, "{\"headers\":{\"Authorization\":\"" + ConfigService.SECRET_MASK + "\"}}");
        assertEquals(List.of("Bearer saved-value"), List.copyOf(new LinkedHashSet<>(authorizations)));

        authorizations.clear();
        testWith(id, "{\"headers\":{\"Authorization\":\"Bearer typed-value\"}}");
        assertEquals(List.of("Bearer typed-value"), List.copyOf(new LinkedHashSet<>(authorizations)));
        assertEquals(before, stored(id));
    }

    @Test
    void aUrlOnAnotherPortDropsTheSavedHeadersAndRefusesTheirMask() throws Exception {
        login();
        var saved = mcpServer("saved_tool", new CopyOnWriteArrayList<>());
        var authorizations = new CopyOnWriteArrayList<String>();
        var moved = mcpServer("moved_tool", authorizations);
        var id = httpServer("pinned", url(saved), "{\"Authorization\":\"Bearer saved-value\"}");
        var before = stored(id);

        var result = testWith(id, "{\"url\":\"" + url(moved) + "\"}");
        assertEquals("true [\"moved_tool\"]", result.get("success") + " " + result.get("toolNames"));
        assertEquals(List.of("none"), List.copyOf(new LinkedHashSet<>(authorizations)));

        assertRefused("400 invalid_request Authorization was saved for the server's previous address and is not sent to"
                + " a new one: enter the value again.", POST("/api/mcp-servers/" + id + "/test", "application/json",
                "{\"url\":\"" + url(moved) + "\",\"headers\":{\"Authorization\":\"" + ConfigService.SECRET_MASK + "\"}}"));
        assertEquals(before, stored(id));
    }

    @Test
    void aMaskedEnvValueMeansTheSavedValueAndOneMatchingNothingIsRefused() {
        login();
        var id = stdioServer("echo", "{\"API_TOKEN\":\"alpha\"}");
        var before = stored(id);
        var mask = ConfigService.maskValue("API_TOKEN", "alpha");

        assertEquals("[\"alpha\"]", testWith(id, "{\"env\":{\"API_TOKEN\":\"" + mask + "\"}}").get("toolNames").toString());
        assertEquals("[\"beta\"]", testWith(id, "{\"env\":{\"API_TOKEN\":\"beta\"}}").get("toolNames").toString());
        assertRefused("400 invalid_request OTHER_TOKEN holds a saved secret's mask rather than a value: enter the value"
                        + " again.", POST("/api/mcp-servers/" + id + "/test", "application/json",
                "{\"env\":{\"OTHER_TOKEN\":\"" + ConfigService.maskValue("OTHER_TOKEN", "x") + "\"}}"));
        assertEquals(before, stored(id));
    }

    @Test
    void theMainAgentTestsAChangeWithoutSavingIt() throws Exception {
        login();
        var candidate = mcpServer("candidate_tool", new CopyOnWriteArrayList<>());
        var id = httpServer("pinned", "http://127.0.0.1:1/mcp", "{}");
        var before = stored(id);
        clearCookies();

        var response = asMain(r -> POST(r, "/api/mcp-servers/" + id + "/test", "application/json",
                "{\"url\":\"" + url(candidate) + "\"}"));

        assertIsOk(response);
        assertEquals("true [\"candidate_tool\"]", body(response).get("success") + " " + body(response).get("toolNames"));
        assertEquals(before, stored(id));
    }

    @Test
    void aTestRunsBehindTheSavedFence() {
        login();
        var plain = stdioServer("echo", "{\"API_TOKEN\":\"alpha\"}");
        var opener = Long.parseLong(created("{\"name\":\"peekaboo\",\"enabled\":false,\"transport\":\"STDIO\","
                + "\"command\":\"/bin/true\",\"mayOpenApps\":true}").get("id").getAsString());
        var before = List.of(stored(plain), stored(opener));

        assertRefused("400 invalid_request A test runs behind the server's saved fence: save a change to runUnfenced,"
                + " fenceReadable or mayOpenApps before testing with it.", POST("/api/mcp-servers/" + plain + "/test",
                "application/json", "{\"runUnfenced\":true}"));
        assertEquals("[\"alpha\"]", testWith(plain, "{\"runUnfenced\":false,\"mayOpenApps\":false}")
                .get("toolNames").toString());

        clearCookies();
        assertRefused("403 operator_only runUnfenced, fenceReadable and mayOpenApps are operator-only: they loosen the"
                + " fence every stdio server starts behind, the same fence the Main Agent's own commands run behind.",
                asMain(r -> POST(r, "/api/mcp-servers/" + plain + "/test", "application/json", "{\"mayOpenApps\":true}")));
        assertRefused("403 operator_only MCP server 'peekaboo' may open apps, so only the operator may change its"
                + " transport, command, arguments or environment: any of them could run code that opens a program outside"
                + " the fence.", asMain(r -> POST(r, "/api/mcp-servers/" + opener + "/test", "application/json",
                "{\"command\":\"/bin/cat\"}")));
        assertEquals(before, List.of(stored(plain), stored(opener)));
    }

    @Test
    void aBodyAPutWouldRefuseIsRefused() {
        login();
        var id = stdioServer("echo", "{}");
        var before = stored(id);

        assertRefused("400 invalid_request The body must be a JSON object",
                POST("/api/mcp-servers/" + id + "/test", "application/json", "[1]"));
        assertRefused("400 invalid_request Unknown transport 'FTP' (expected STDIO or HTTP)",
                POST("/api/mcp-servers/" + id + "/test", "application/json", "{\"transport\":\"FTP\"}"));
        assertRefused("400 invalid_request HTTP transport requires url",
                POST("/api/mcp-servers/" + id + "/test", "application/json", "{\"transport\":\"HTTP\"}"));
        assertEquals(before, stored(id));
    }

    /** What the test changes nothing of: a fresh transaction's read of the row's config and connection state. */
    private record Stored(String configJson, boolean enabled, McpServer.Status status, String lastError) {}

    private static Stored stored(long id) {
        return Tx.run(() -> {
            McpServer row = McpServer.findById(id);
            return new Stored(row.configJson, row.enabled, row.status, row.lastError);
        });
    }

    private static String liveState(String name) {
        return McpConnectionManager.status(name) + " "
                + McpConnectionManager.tools(name).stream().map(McpToolDef::name).toList();
    }

    private JsonObject testWith(long id, String body) {
        var response = POST("/api/mcp-servers/" + id + "/test", "application/json", body);
        assertIsOk(response);
        return body(response);
    }

    private static JsonObject body(Http.Response response) {
        return JsonParser.parseString(getContent(response)).getAsJsonObject();
    }

    private static void assertRefused(String expected, Http.Response response) {
        var body = body(response);
        assertEquals(expected, response.status + " " + body.get("code").getAsString() + " "
                + body.get("message").getAsString());
    }

    /**
     * A 2026-07-28 MCP server over HTTP with one tool, {@code tool}; each request's {@code Authorization} header, or
     * {@code none}, is added to {@code authorizations}.
     */
    private MockWebServer mcpServer(String tool, List<String> authorizations) throws Exception {
        var http = new MockWebServer();
        http.setDispatcher(new Dispatcher() {
            @Override
            public MockResponse dispatch(RecordedRequest request) {
                authorizations.add(Objects.requireNonNullElse(request.getHeaders().get("Authorization"), "none"));
                if (!(JsonRpc.decode(request.getBody().utf8()) instanceof JsonRpc.Request r)) {
                    return new MockResponse.Builder().code(202).build();
                }
                return switch (r.method()) {
                    case "server/discover" -> rpc(r.id(),
                            "{\"supportedVersions\":[\"2026-07-28\"],\"capabilities\":{\"tools\":{}}}");
                    case "tools/list" -> rpc(r.id(), "{\"tools\":[{\"name\":\"" + tool + "\",\"description\":\"T.\","
                            + "\"inputSchema\":{\"type\":\"object\"}}]}");
                    default -> rpc(r.id(), "{}");
                };
            }
        });
        http.start();
        servers.add(http);
        return http;
    }

    private static MockResponse rpc(Object id, String result) {
        return new MockResponse.Builder().code(200).addHeader("Content-Type", "application/json")
                .body("{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"result\":" + result + "}").build();
    }

    private static String url(MockWebServer server) {
        return server.url("/mcp").toString();
    }

    private static long httpServer(String name, String url, String headers) {
        var cfg = new JsonObject();
        cfg.addProperty("url", url);
        cfg.add("headers", JsonParser.parseString(headers));
        return save(name, McpServer.Transport.HTTP, cfg.toString(), false);
    }

    private static long stdioServer(String name, String env) {
        var cfg = new JsonObject();
        cfg.addProperty("command", "/bin/sh");
        cfg.add("args", GSON.toJsonTree(List.of("-c", ENV_ECHO_SERVER)));
        cfg.add("env", JsonParser.parseString(env));
        return save(name, McpServer.Transport.STDIO, cfg.toString(), false);
    }

    private static long connectedHttpServer(String name, String url) {
        var id = httpServer(name, url, "{}");
        Tx.run(() -> {
            McpServer row = McpServer.findById(id);
            row.enabled = true;
            row.save();
            return null;
        });
        McpConnectionManager.connect(Tx.run(() -> McpServer.<McpServer>findById(id)));
        AwaitFixture.await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
            assertEquals(McpServer.Status.CONNECTED, McpConnectionManager.status(name),
                    () -> "never connected: " + McpConnectionManager.lastError(name));
            assertEquals(McpServer.Status.CONNECTED, stored(id).status(), "the CONNECTED status was never stored");
        });
        return id;
    }

    private static long save(String name, McpServer.Transport transport, String configJson, boolean enabled) {
        return Tx.run(() -> {
            var row = new McpServer();
            row.name = name;
            row.enabled = enabled;
            row.transport = transport;
            row.configJson = configJson;
            row.save();
            return row.id;
        });
    }

    private void login() {
        assertIsOk(POST("/api/auth/login", "application/json", "{\"username\":\"admin\",\"password\":\"changeme\"}"));
    }

    private JsonObject created(String body) {
        var response = POST("/api/mcp-servers", "application/json", body);
        assertIsOk(response);
        return body(response);
    }

    /** A jclaw_api call from the Main Agent, as ApiMcpServersControllerTest sends one. */
    private Http.Response asMain(Function<Http.Request, Http.Response> send) {
        long agentId = Tx.run(() -> {
            var found = Agent.findByName(Agent.MAIN_AGENT_NAME);
            return found != null ? found.id
                    : AgentService.create(Agent.MAIN_AGENT_NAME, "openrouter", "gpt-4.1").id;
        });
        var request = newRequest();
        request.headers.put("authorization", new Http.Header("authorization", "Bearer " + AuthFixture.seedBearerToken()));
        request.headers.put(RequestPrincipal.AGENT_ID_HEADER,
                new Http.Header(RequestPrincipal.AGENT_ID_HEADER, String.valueOf(agentId)));
        try {
            return send.apply(request);
        } finally {
            clearCookies();
        }
    }
}
