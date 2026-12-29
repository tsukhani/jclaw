import agents.ToolContext;
import agents.ToolRegistry;
import agents.ToolRegistry.Tool;
import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import controllers.RequestPrincipal;
import jakarta.transaction.Synchronization;
import mcp.LoosenedServerPrograms;
import mcp.McpAppPage;
import mcp.McpConnectionManager;
import mcp.McpGrants;
import mcp.McpServerFence;
import mcp.McpToolAdapter;
import mcp.McpToolDef;
import mcp.jsonrpc.JsonRpc;
import mockwebserver3.Dispatcher;
import mockwebserver3.MockResponse;
import mockwebserver3.MockWebServer;
import mockwebserver3.RecordedRequest;
import models.Agent;
import models.AgentSkillAllowedTool;
import models.EventLog;
import models.McpServer;
import models.McpServer.Protocol;
import org.hibernate.engine.spi.SessionFactoryImplementor;
import org.hibernate.event.service.spi.EventListenerGroup;
import org.hibernate.event.spi.PostInsertEventListener;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import play.Play;
import play.db.jpa.JPA;
import play.mvc.Http;
import play.test.Fixtures;
import play.test.FunctionalTest;
import services.AgentService;
import services.BackgroundProcesses;
import services.ConfigService;
import services.ConversationService;
import services.EventLogger;
import services.KeptSkillFiles;
import services.McpServerService;
import services.NotificationBus;
import services.SkillPromotionService;
import services.Tx;
import tools.HarnessSandbox;
import tools.HarnessSandbox.CustomAgentOverride;
import tools.ShellExecTool;
import utils.AppClock;
import utils.CircuitBreaker.State;
import utils.CircuitBreakers;
import utils.SandboxHiddenRoots;
import utils.ToolErrorTemplates;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Functional HTTP tests for {@code ApiMcpServersController} (JCLAW-33).
 * Covers auth gating, CRUD round-trips, the test endpoint, and the
 * delete path's downstream cleanup (allowlist + tool registry).
 */
class ApiMcpServersControllerTest extends FunctionalTest {

    @BeforeEach
    void setUp() {
        // Real stdio servers, fenced on a host with a sandbox and refused on one without (JF-396): the fence is
        // McpServerFenceTest's to test, these the MCP machinery's.
        ShellSandboxDefaults.resetUnconfined();
        Fixtures.deleteDatabase();
        AuthFixture.seedAdminPassword("changeme");
        McpConnectionManager.shutdown();
    }

    @AfterEach
    void tearDown() {
        try {
            McpConnectionManager.shutdown();
        } finally {
            ShellSandboxDefaults.reset();
        }
    }

    // ==================== auth ====================

    @Test
    void listRequiresAuth() {
        var response = GET("/api/mcp-servers");
        assertEquals(401, response.status.intValue());
    }

    @Test
    void createRequiresAuth() {
        var response = POST("/api/mcp-servers", "application/json",
                "{\"name\":\"x\",\"transport\":\"HTTP\",\"url\":\"http://x\"}");
        assertEquals(401, response.status.intValue());
    }

    // ==================== list ====================

    @Test
    void listReturnsEmptyArrayWithNoServers() {
        login();
        var response = GET("/api/mcp-servers");
        assertIsOk(response);
        assertEquals("[]", getContent(response).trim());
    }

    @Test
    void listReturnsCreatedServerWithRuntimeStatus() {
        login();
        createHttpServer("remote", "http://127.0.0.1:1/mcp", false);
        var response = GET("/api/mcp-servers");
        var content = getContent(response);
        assertTrue(content.contains("\"name\":\"remote\""));
        assertTrue(content.contains("\"transport\":\"HTTP\""));
        assertTrue(content.contains("\"status\""), "status field must be present: " + content);
    }

    @Test
    void aListRowIsTheSingleReadWithoutItsToolsAndKeepsTheToolCount() throws Exception {
        // JF-137: with every tool's description, the list of 26 live servers outgrew what jclaw_api returns.
        login();
        withViewServer(server -> {
            // The connect writes its status in the background; read once it has, so both reads see one row.
            AwaitFixture.await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertEquals(
                    McpServer.Status.CONNECTED, Tx.run(() -> McpServer.findByName(server).status),
                    "the CONNECTED status was never stored"));
            JsonObject row = null;
            for (var e : JsonParser.parseString(getContent(GET("/api/mcp-servers"))).getAsJsonArray()) {
                if (e.getAsJsonObject().get("name").getAsString().equals(server)) row = e.getAsJsonObject();
            }
            assertNotNull(row, "the connected server is listed");
            var single = JsonParser.parseString(getContent(GET("/api/mcp-servers/" + row.get("id").getAsLong())))
                    .getAsJsonObject();

            var tools = single.remove("tools").getAsJsonArray();
            assertEquals(single, row, "the list row is the single read without its tools");
            assertEquals(tools.size(), row.get("toolCount").getAsInt());
            var first = tools.get(0).getAsJsonObject();
            assertEquals("search_table", first.get("name").getAsString());
            assertEquals("Table.", first.get("description").getAsString());
        });
    }

    // ==================== create ====================

    @Test
    void createPersistsHttpServer() {
        login();
        var resp = POST("/api/mcp-servers", "application/json", """
                {"name":"remote","enabled":false,"transport":"HTTP",
                 "url":"http://127.0.0.1:1/mcp",
                 "headers":{"Authorization":"Bearer t"}}
                """);
        assertIsOk(resp);
        var content = getContent(resp);
        assertTrue(content.contains("\"name\":\"remote\""));
        assertTrue(content.contains("\"url\":\"http://127.0.0.1:1/mcp\""));
        assertTrue(content.contains("\"Authorization\""), "headers must round-trip");
    }

    @Test
    void createPersistsStdioServer() {
        login();
        var resp = POST("/api/mcp-servers", "application/json", """
                {"name":"local","enabled":false,"transport":"STDIO",
                 "command":"node","args":["script.js"],
                 "env":{"TOKEN":"abc"}}
                """);
        assertIsOk(resp);
        var content = getContent(resp);
        assertTrue(content.contains("\"command\":\"node\""));
        assertTrue(content.contains("\"args\":[\"script.js\"]"), content);
        assertTrue(content.contains("\"TOKEN\""));
    }

    @Test
    void createRejectsDuplicateName() {
        login();
        createHttpServer("dup", "http://127.0.0.1:1/mcp", false);
        var resp = POST("/api/mcp-servers", "application/json", """
                {"name":"dup","enabled":false,"transport":"HTTP","url":"http://x/mcp"}
                """);
        assertEquals(409, resp.status.intValue());
    }

    /**
     * Three create-rejection shapes, each refused with the reason the Settings form shows and storing nothing:
     * bad slug, HTTP transport with no url, STDIO transport with no command.
     */
    @ParameterizedTest(name = "createRejects[{0}]")
    @CsvSource(delimiter = '|', value = {
            "BadName              | {\"name\":\"bad name\",\"enabled\":false,\"transport\":\"HTTP\",\"url\":\"http://x/mcp\"} | name must match ^\\w[\\w-]{0,63}$",
            "HttpWithoutUrl       | {\"name\":\"noUrl\",\"enabled\":false,\"transport\":\"HTTP\"}                                | HTTP transport requires url",
            "StdioWithoutCommand  | {\"name\":\"noCmd\",\"enabled\":false,\"transport\":\"STDIO\"}                               | STDIO transport requires command"
    })
    void createRejectsInvalidPayload(String label, String body, String message) {
        login();
        var resp = POST("/api/mcp-servers", "application/json", body);
        assertRefused("400 invalid_request " + message, resp);
        var name = JsonParser.parseString(body).getAsJsonObject().get("name").getAsString();
        assertNull(Tx.run(() -> McpServer.findByName(name)), label);
    }

    @Test
    void anEnabledServersConnectStartsOnceItsRowIsCommittedAndItsFirstStatusIsStored() throws Exception {
        login();
        var name = "fresh-" + UUID.randomUUID().toString().substring(0, 8);
        var reached = new CountDownLatch(1);
        var released = new CountDownLatch(1);
        try (var http = new MockWebServer()) {
            // The handshake waits here, so the connect's first status is the only one it stores meanwhile.
            http.setDispatcher(new Dispatcher() {
                @Override
                public MockResponse dispatch(RecordedRequest request) throws InterruptedException {
                    reached.countDown();
                    released.await(10, TimeUnit.SECONDS);
                    return new MockResponse.Builder().code(503).build();
                }
            });
            http.start();
            try {
                var answer = new AtomicReference<JsonObject>();

                // The connect writes its first status before its handshake reaches the server.
                var connectedFirst = aConnectionStartedBeforeTheInsertCommitted(name, reached, () -> answer.set(created(
                        "{\"name\":\"" + name + "\",\"transport\":\"HTTP\",\"url\":\"" + http.url("/mcp") + "\"}")));

                awaitCommitted(() -> McpServer.findByName(name).status == McpServer.Status.CONNECTING,
                        () -> "the connect's first status was never stored: "
                                + Tx.run(() -> McpServer.findByName(name).status));
                assertFalse(connectedFirst, "the connect started before the server's row was committed");
                assertEquals("CONNECTING", answer.get().get("status").getAsString(), "the answer's status");
                assertTrue(McpConnectionManager.connectedServerNames().contains(name), "the server is connecting");
            } finally {
                released.countDown();
            }
        }
    }

    @Test
    void aDisabledServerIsAnsweredDisconnectedAndNotConnected() {
        login();
        var name = "off-" + UUID.randomUUID().toString().substring(0, 8);
        var before = AppClock.now();

        var answer = created("{\"name\":\"" + name + "\",\"enabled\":false,\"transport\":\"HTTP\","
                + "\"url\":\"http://127.0.0.1:1/mcp\"}");

        var after = AppClock.now();
        assertEquals("DISCONNECTED", answer.get("status").getAsString());
        assertFalse(McpConnectionManager.connectedServerNames().contains(name), "no connection");
        var stored = Tx.run(() -> McpServer.findByName(name));
        assertEquals(McpServer.Status.DISCONNECTED, stored.status);
        // The status above is the column's default; the disconnect time is the reset's own.
        var disconnectedAt = Objects.requireNonNull(stored.lastDisconnectedAt, "the reset's disconnect time");
        // Widened to the column's microseconds, which may round up.
        assertFalse(disconnectedAt.isBefore(before.truncatedTo(ChronoUnit.MICROS)), disconnectedAt + " before " + before);
        assertFalse(disconnectedAt.isAfter(after.truncatedTo(ChronoUnit.MICROS).plus(1, ChronoUnit.MICROS)),
                disconnectedAt + " after " + after);
    }

    /**
     * Runs {@code create}, a request adding the server {@code name}, and returns whether a connection of the server's
     * existed when the transaction that inserted its row began to commit. The commit then waits for
     * {@code handshakeReached}, which counts down when that connection's handshake reaches the server: {@code doConnect}
     * writes its first status, CONNECTING, before it sends the handshake, so a slow commit lets that write run ahead of
     * it, and a connect started too soon is caught every time.
     */
    private static boolean aConnectionStartedBeforeTheInsertCommitted(String name, CountDownLatch handshakeReached,
                                                                      Runnable create) {
        hookInserts();
        var started = new AtomicBoolean();
        onInsert.set(event -> {
            if (!(event.getEntity() instanceof McpServer row) || !name.equals(row.name)) return;
            event.getSession().getTransaction().registerSynchronization(new Synchronization() {
                @Override
                public void beforeCompletion() {
                    if (!McpConnectionManager.connectedServerNames().contains(name)) return;
                    started.set(true);
                    try {
                        handshakeReached.await(10, TimeUnit.SECONDS);
                    } catch (InterruptedException _) {
                        Thread.currentThread().interrupt();
                    }
                }

                @Override
                public void afterCompletion(int status) {
                    // only the commit's start is held
                }
            });
        });
        try {
            create.run();
        } finally {
            onInsert.set(null);
        }
        return started.get();
    }

    /** What {@link #hookInserts}'s listener runs for each insert, while a test sets it. */
    private static final AtomicReference<@Nullable PostInsertEventListener> onInsert = new AtomicReference<>();
    private static final AtomicReference<@Nullable EventListenerGroup<PostInsertEventListener>> hookedInserts =
            new AtomicReference<>();

    /**
     * Appends, once per session factory, the listener that runs {@link #onInsert}. It is never taken out again: a group
     * is put back only by clearing it and appending its listeners, and an insert made in between runs none of them.
     * Doing that to the flush group lost a write: a commit flushing then wrote nothing.
     */
    private static void hookInserts() {
        var inserts = Tx.run(() -> JPA.em().getEntityManagerFactory().unwrap(SessionFactoryImplementor.class))
                .getEventListenerGroups().eventListenerGroup_POST_INSERT;
        if (hookedInserts.getAndSet(inserts) == inserts) return;
        inserts.appendListener(event -> {
            var hook = onInsert.get();
            if (hook != null) hook.onPostInsert(event);
        });
    }

    // ==================== update ====================

    @Test
    void updateTogglesEnabled() {
        login();
        var id = createHttpServer("toggle", "http://127.0.0.1:1/mcp", false);
        var resp = PUT("/api/mcp-servers/" + id, "application/json", "{\"enabled\":true}");
        assertIsOk(resp);
        var content = getContent(resp);
        assertTrue(content.contains("\"enabled\":true"));
    }

    @Test
    void updateChangesTransportRebuildsConfig() {
        login();
        var id = createHttpServer("morph", "http://127.0.0.1:1/mcp", false);
        var resp = PUT("/api/mcp-servers/" + id, "application/json", """
                {"transport":"STDIO","command":"node","args":["x.js"]}
                """);
        assertIsOk(resp);
        var content = getContent(resp);
        assertTrue(content.contains("\"transport\":\"STDIO\""));
        assertTrue(content.contains("\"command\":\"node\""));
        assertEquals("{\"command\":\"node\",\"args\":[\"x.js\"]}", storedConfig(Long.parseLong(id), "morph"),
                "the old transport's fields are dropped from the stored row");
    }

    @Test
    void updateRejectsRenameToExistingName() {
        login();
        createHttpServer("a", "http://x/mcp", false);
        var idB = createHttpServer("b", "http://y/mcp", false);
        var resp = PUT("/api/mcp-servers/" + idB, "application/json", "{\"name\":\"a\"}");
        assertEquals(409, resp.status.intValue());
    }

    @Test
    void anUpdateIsValidatedAsACreateIsAndARefusedOneStoresNothing() {
        login();
        var id = Long.parseLong(createHttpServer("checked", "http://127.0.0.1:1/mcp", false));
        var config = Tx.run(() -> McpServer.<McpServer>findById(id).configJson);

        assertRefused("400 invalid_request name must match ^\\w[\\w-]{0,63}$",
                PUT("/api/mcp-servers/" + id, "application/json", "{\"name\":\"bad name\"}"));
        assertRefused("400 invalid_request HTTP transport url rejected: SSRF guard: host is a blocked IP literal: "
                + "169.254.169.254",
                PUT("/api/mcp-servers/" + id, "application/json", "{\"url\":\"http://169.254.169.254/latest\"}"));

        assertEquals("checked " + config, Tx.run(() -> {
            McpServer row = McpServer.findById(id);
            return row.name + " " + row.configJson;
        }));
    }

    @Test
    void renamingAConnectedServerStopsItUnderItsOldNameAndConnectsItUnderTheNew() throws Exception {
        login();
        withViewServer(server -> {
            var renamed = server + "-renamed";
            var id = Tx.run(() -> McpServer.findByName(server).id);
            assertEquals(VIEW_TOOL_NAMES, toolNames(server), "control: connected with its tools");
            assertEquals(published(server), registered(server), "control: its tools are in the registry");
            try {
                assertIsOk(PUT("/api/mcp-servers/" + id, "application/json", "{\"name\":\"" + renamed + "\"}"));

                assertEquals(McpServer.Status.DISCONNECTED, McpConnectionManager.status(server));
                assertEquals(List.of(), toolNames(server));
                assertEquals(List.of(), registered(server));
                awaitConnected(renamed);
                assertEquals(VIEW_TOOL_NAMES, toolNames(renamed));
                assertEquals(published(renamed), registered(renamed));
            } finally {
                McpConnectionManager.stop(renamed);
                CircuitBreakers.remove("mcp:" + renamed);
            }
        });
    }

    private static List<String> toolNames(String server) {
        return McpConnectionManager.tools(server).stream().map(McpToolDef::name).toList();
    }

    /** The ToolRegistry entries a connected view server publishes: its handle and one per tool. */
    private static List<String> published(String server) {
        return Stream.concat(Stream.of(McpServer.toolName(server, null)),
                VIEW_TOOL_NAMES.stream().map(tool -> McpServer.toolName(server, tool))).sorted().toList();
    }

    /** What the ToolRegistry holds under {@code server}'s name. */
    private static List<String> registered(String server) {
        var handle = McpServer.toolName(server, null);
        return ToolRegistry.listTools().stream().map(Tool::name)
                .filter(name -> name.equals(handle) || name.startsWith(handle + "_")).sorted().toList();
    }

    @Test
    void updateWithExplicitNullNameKeepsCurrentName() {
        login();
        var id = createHttpServer("keepme", "http://127.0.0.1:1/mcp", false);
        var resp = PUT("/api/mcp-servers/" + id, "application/json", "{\"name\":null}");
        assertIsOk(resp);
        assertTrue(getContent(resp).contains("\"name\":\"keepme\""), getContent(resp));
    }

    @Test
    void updateUnknownIdReturns404() {
        login();
        var resp = PUT("/api/mcp-servers/999999", "application/json", "{\"enabled\":true}");
        assertEquals(404, resp.status.intValue());
    }

    @Test
    void updateNonNumericIdReturns404() {
        login();
        var resp = PUT("/api/mcp-servers/abc", "application/json", "{\"enabled\":true}");
        assertEquals(404, resp.status.intValue());
    }

    // ==================== delete ====================

    @Test
    void aDeleteAnswersOkAndTheRowLeavesTheList() {
        login();
        var id = createHttpServer("doomed", "http://127.0.0.1:1/mcp", false);
        var resp = DELETE("/api/mcp-servers/" + id);
        assertIsOk(resp);
        assertEquals("{\"status\":\"ok\",\"deleted\":true}", getContent(resp));
        assertEquals("[]", getContent(GET("/api/mcp-servers")).trim());
    }

    @Test
    void deleteAlsoClearsAllowlistRows() {
        login();
        var id = createHttpServer("clean", "http://127.0.0.1:1/mcp", false);
        // A stray allowlist row the DELETE must clear.
        Tx.run(() -> {
            var agent = new Agent();
            agent.name = "clean-agent";
            agent.modelProvider = "openrouter";
            agent.modelId = "gpt-4.1";
            agent.enabled = true;
            agent.save();
            var row = new AgentSkillAllowedTool();
            row.agent = agent;
            row.skillName = "mcp:clean";
            row.toolName = "echo";
            row.save();
            return null;
        });
        // Confirms the seed committed before the DELETE runs; normally one no-spin read.
        awaitCommitted(() ->
                AgentSkillAllowedTool.count("skillName = ?1", "mcp:clean") == 1L,
                "seeded allowlist row never became visible to a fresh Tx");
        var resp = DELETE("/api/mcp-servers/" + id);
        assertIsOk(resp);
        // Spin until the controller's commit is visible to a fresh Tx; normally one no-spin read.
        awaitCommitted(() -> AgentSkillAllowedTool.count("skillName = ?1", "mcp:clean") == 0L,
                () -> "delete must cascade through stop() and clear allowlist rows; " + cleanupDiagnostics());
    }

    @Test
    void aDeleteWhoseAllowlistClearHitsADatabaseErrorLogsItDeletesTheServerAndAnswers200() {
        login();
        var name = "unclearable-" + System.nanoTime();
        var id = createHttpServer(name, "http://127.0.0.1:1/mcp", false);
        var prefix = "Failed to clear allowlist for '%s': ".formatted(name);

        McpConnectionManager.failAllowlistClearsForTest(true);
        List<EventLogger.Captured> warned;
        try {
            warned = EventLogger.captureMatchingForTest(e -> e.message().startsWith(prefix), _ -> {
                var resp = DELETE("/api/mcp-servers/" + id);
                assertIsOk(resp);
                assertEquals("{\"status\":\"ok\",\"deleted\":true}", getContent(resp));
            });
        } finally {
            McpConnectionManager.failAllowlistClearsForTest(false);
        }

        assertEquals(List.of("WARN MCP_TOOL_UNREGISTER"),
                warned.stream().map(e -> e.level() + " " + e.category()).toList());
        assertNull(Tx.run(() -> McpServer.findByName(name)), "the failed clear left the delete to commit");
    }

    // ==================== JCLAW-1331: masked secrets written back ====================

    @Test
    void savingAStdioServerAsItWasReadKeepsItsSecretEnvValues() {
        login();
        var view = created("""
                {"name":"keeps","enabled":false,"transport":"STDIO","command":"node","args":["s.js"],
                 "env":{"GITHUB_TOKEN":"ghp_real_secret","NODE_ENV":"production"}}
                """);
        var env = view.getAsJsonObject("env");
        assertEquals("****", env.get("GITHUB_TOKEN").getAsString(), view.toString());

        var body = new JsonObject();
        body.addProperty("name", "kept");
        body.addProperty("command", "node");
        body.add("args", view.get("args"));
        body.add("env", env);
        assertIsOk(PUT("/api/mcp-servers/" + view.get("id").getAsLong(), "application/json", body.toString()));

        var stored = storedConfig(view.get("id").getAsLong(), "kept");
        assertTrue(stored.contains("\"GITHUB_TOKEN\":\"ghp_real_secret\""), stored);
        assertTrue(stored.contains("\"NODE_ENV\":\"production\""), stored);
    }

    @Test
    void savingAnHttpServerAsItWasReadKeepsItsHeaderValues() {
        login();
        var view = created("""
                {"name":"remote-keeps","enabled":false,"transport":"HTTP","url":"http://127.0.0.1:1/mcp",
                 "headers":{"Authorization":"Bearer real-token","X-Tier":"gold"}}
                """);
        var headers = view.getAsJsonObject("headers");
        assertEquals("{\"Authorization\":\"****\",\"X-Tier\":\"****\"}", headers.toString(), view.toString());

        var body = new JsonObject();
        body.addProperty("name", "remote-kept");
        body.addProperty("url", "http://127.0.0.1:1/mcp");
        body.add("headers", headers);
        assertIsOk(PUT("/api/mcp-servers/" + view.get("id").getAsLong(), "application/json", body.toString()));

        var stored = storedConfig(view.get("id").getAsLong(), "remote-kept");
        assertTrue(stored.contains("\"Authorization\":\"Bearer real-token\""), stored);
        assertTrue(stored.contains("\"X-Tier\":\"gold\""), stored);
    }

    @Test
    void aMaskThatMatchesNothingStoredUnderItsNameIsRefused() {
        login();
        var view = created("""
                {"name":"renamed","enabled":false,"transport":"STDIO","command":"node",
                 "env":{"GITHUB_TOKEN":"ghp_real_secret"}}
                """);
        var id = view.get("id").getAsLong();

        var renamed = PUT("/api/mcp-servers/" + id, "application/json",
                "{\"command\":\"node\",\"env\":{\"GH_TOKEN\":\"****\"}}");
        assertStatus(400, renamed);
        assertTrue(getContent(renamed).contains("GH_TOKEN"), getContent(renamed));
        assertTrue(storedConfig(id, "renamed").contains("ghp_real_secret"));

        var copied = POST("/api/mcp-servers", "application/json", """
                {"name":"copy","enabled":false,"transport":"HTTP","url":"http://127.0.0.1:1/mcp",
                 "headers":{"Authorization":"****"}}
                """);
        assertStatus(400, copied);
    }

    // ==================== an update merges over the stored config ====================

    @Test
    void aPutWithoutEnvKeepsTheServersEnvSecrets() {
        login();
        var id = created("""
                {"name":"no-env","enabled":false,"transport":"STDIO","command":"node","args":["v1.js"],
                 "env":{"API_KEY":"sk-real-secret","NODE_ENV":"production"}}
                """).get("id").getAsLong();

        assertIsOk(PUT("/api/mcp-servers/" + id, "application/json",
                "{\"name\":\"no-env-v2\",\"command\":\"node\",\"args\":[\"v2.js\"]}"));

        assertEquals("""
                {"command":"node","args":["v2.js"],"env":{"API_KEY":"sk-real-secret","NODE_ENV":"production"}}""",
                storedConfig(id, "no-env-v2"));
    }

    @Test
    void aPutChangesAndRemovesOnlyTheEnvKeysItNames() {
        login();
        var id = created("""
                {"name":"env-keys","enabled":false,"transport":"STDIO","command":"node",
                 "env":{"API_KEY":"sk-real-secret","NODE_ENV":"production","DEBUG":"1"}}
                """).get("id").getAsLong();

        assertIsOk(PUT("/api/mcp-servers/" + id, "application/json",
                "{\"name\":\"env-keys-v2\",\"command\":\"node\",\"env\":{\"NODE_ENV\":\"test\",\"DEBUG\":null}}"));

        assertEquals("""
                {"command":"node","env":{"API_KEY":"sk-real-secret","NODE_ENV":"test"}}""",
                storedConfig(id, "env-keys-v2"));
    }

    // ==================== JCLAW-388: requiresApproval flag round-trip ====================

    @Test
    void createDefaultsRequiresApprovalToFalseWhenOmitted() {
        login();
        var resp = POST("/api/mcp-servers", "application/json", """
                {"name":"noflag","enabled":false,"transport":"HTTP","url":"http://127.0.0.1:1/mcp"}
                """);
        assertIsOk(resp);
        assertTrue(getContent(resp).contains("\"requiresApproval\":false"),
                "absent flag must default to false in the response: " + getContent(resp));
    }

    @Test
    void createPersistsRequiresApprovalTrue() {
        login();
        var resp = POST("/api/mcp-servers", "application/json", """
                {"name":"gated","enabled":false,"requiresApproval":true,
                 "transport":"HTTP","url":"http://127.0.0.1:1/mcp"}
                """);
        assertIsOk(resp);
        assertTrue(getContent(resp).contains("\"requiresApproval\":true"),
                "supplied flag must round-trip true: " + getContent(resp));
        // Confirm it really persisted by re-reading via GET.
        var listing = getContent(GET("/api/mcp-servers"));
        assertTrue(listing.contains("\"name\":\"gated\"") && listing.contains("\"requiresApproval\":true"),
                "persisted flag must surface on a fresh read: " + listing);
    }

    @Test
    void updateTogglesRequiresApproval() {
        login();
        var id = createHttpServer("toggle-approval", "http://127.0.0.1:1/mcp", false);
        var on = PUT("/api/mcp-servers/" + id, "application/json", "{\"requiresApproval\":true}");
        assertIsOk(on);
        assertTrue(getContent(on).contains("\"requiresApproval\":true"));
        var off = PUT("/api/mcp-servers/" + id, "application/json", "{\"requiresApproval\":false}");
        assertIsOk(off);
        assertTrue(getContent(off).contains("\"requiresApproval\":false"));
    }

    @Test
    void updateOmittingRequiresApprovalLeavesItIntact() {
        login();
        // Create with the flag on, then PUT an unrelated field; the flag must
        // survive (partial update must not silently reset it to default).
        var resp = POST("/api/mcp-servers", "application/json", """
                {"name":"keepflag","enabled":false,"requiresApproval":true,
                 "transport":"HTTP","url":"http://127.0.0.1:1/mcp"}
                """);
        assertIsOk(resp);
        var id = Pattern.compile("\"id\":(\\d+)")
                .matcher(getContent(resp)).results().findFirst().orElseThrow().group(1);
        var put = PUT("/api/mcp-servers/" + id, "application/json", "{\"enabled\":true}");
        assertIsOk(put);
        assertTrue(getContent(put).contains("\"requiresApproval\":true"),
                "a PUT that omits requiresApproval must not reset it: " + getContent(put));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
            "requiresApproval | 1",
            "requiresApproval | \"yes\"",
            "requiresApproval | {}",
            "enabled          | 1",
            "enabled          | \"yes\"",
            "enabled          | {}",
    })
    void anUpdateWithANonBooleanFlagIsRefusedAndTheApprovalGateStays(String key, String value) {
        login();
        long id = Tx.run(() -> {
            var row = new McpServer();
            row.name = "gated";
            row.enabled = true;
            row.requiresApproval = true;
            row.transport = McpServer.Transport.HTTP;
            row.configJson = "{\"url\":\"http://127.0.0.1:1/mcp\"}";
            row.save();
            return row.id;
        });

        var response = PUT("/api/mcp-servers/" + id, "application/json",
                "{\"name\":\"renamed\",\"" + key + "\":" + value + "}");

        assertRefused("400 invalid_request " + key + " must be true or false", response);
        assertEquals("gated enabled=true requiresApproval=true", Tx.run(() -> {
            McpServer row = McpServer.findById(id);
            return row.name + " enabled=" + row.enabled + " requiresApproval=" + row.requiresApproval;
        }));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
            "requiresApproval | 1",
            "requiresApproval | {}",
            "enabled          | \"yes\"",
            "enabled          | {}",
    })
    void aCreateWithANonBooleanFlagIsRefusedAndAddsNoServer(String key, String value) {
        login();

        var response = POST("/api/mcp-servers", "application/json", "{\"name\":\"mistyped\",\"" + key + "\":" + value
                + ",\"transport\":\"HTTP\",\"url\":\"http://127.0.0.1:1/mcp\"}");

        assertRefused("400 invalid_request " + key + " must be true or false", response);
        assertEquals(0L, (long) Tx.run(() -> McpServer.count("name = ?1", "mistyped")));
    }

    private static final String NULL_FLAGS = "\"enabled\":null,\"requiresApproval\":null,\"offerViewToolsEverywhere\":null,"
            + "\"runUnfenced\":null,\"mayOpenApps\":null,";

    private static String flagsOf(JsonObject view) {
        return Stream.of("enabled", "requiresApproval", "offerViewToolsEverywhere", "runUnfenced", "mayOpenApps")
                .map(flag -> flag + "=" + view.get(flag)).collect(Collectors.joining(" "));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", NULL_FLAGS})
    void aCreateWhoseFlagsAreOmittedOrNullIsEnabledWithEveryOtherFlagOff(String flags) {
        login();

        var made = created("{" + flags + "\"name\":\"defaults\",\"transport\":\"HTTP\",\"url\":\"http://127.0.0.1:1/mcp\"}");

        assertEquals("enabled=true requiresApproval=false offerViewToolsEverywhere=false runUnfenced=false mayOpenApps=false",
                flagsOf(made));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", NULL_FLAGS})
    void anUpdateWhoseFlagsAreOmittedOrNullKeepsTheStoredOnes(String flags) {
        login();
        var id = created("{\"name\":\"kept\",\"enabled\":false,\"requiresApproval\":true,\"offerViewToolsEverywhere\":true,"
                + "\"transport\":\"HTTP\",\"url\":\"http://127.0.0.1:1/mcp\"}").get("id").getAsLong();

        var response = PUT("/api/mcp-servers/" + id, "application/json", "{" + flags + "\"name\":\"kept-too\"}");

        assertIsOk(response);
        var saved = JsonParser.parseString(getContent(response)).getAsJsonObject();
        assertEquals("kept-too", saved.get("name").getAsString());
        assertEquals("enabled=false requiresApproval=true offerViewToolsEverywhere=true runUnfenced=false mayOpenApps=false",
                flagsOf(saved));
    }

    // ==================== Offer view tools on every channel ====================

    private static boolean viewToolsEverywhere(JsonElement view) {
        return view.getAsJsonObject().get("offerViewToolsEverywhere").getAsBoolean();
    }

    @Test
    void theViewToolsSettingDefaultsOffAndRoundTripsThroughTheApiAndTheColumn() {
        login();
        var off = created("""
                {"name":"plainviews","enabled":false,"transport":"HTTP","url":"http://127.0.0.1:1/mcp"}
                """);
        assertFalse(viewToolsEverywhere(off), off.toString());
        var on = created("""
                {"name":"n8n","enabled":false,"offerViewToolsEverywhere":true,"transport":"HTTP","url":"http://127.0.0.1:1/mcp"}
                """);
        assertTrue(viewToolsEverywhere(on), on.toString());
        var id = on.get("id").getAsLong();
        assertTrue(viewToolsEverywhere(JsonParser.parseString(getContent(GET("/api/mcp-servers/" + id)))));
        assertTrue(Tx.run(() -> McpServer.<McpServer>findById(id).offerViewToolsEverywhere), "the column holds it");

        var listed = new HashMap<String, Boolean>();
        JsonParser.parseString(getContent(GET("/api/mcp-servers"))).getAsJsonArray().forEach(row ->
                listed.put(row.getAsJsonObject().get("name").getAsString(), viewToolsEverywhere(row)));
        assertEquals(Boolean.TRUE, listed.get("n8n"));
        assertEquals(Boolean.FALSE, listed.get("plainviews"));

        var renamed = PUT("/api/mcp-servers/" + id, "application/json", "{\"name\":\"n8n-mcp\"}");
        assertIsOk(renamed);
        assertTrue(viewToolsEverywhere(JsonParser.parseString(getContent(renamed))), "a PUT that omits it keeps it");
        var cleared = PUT("/api/mcp-servers/" + id, "application/json", "{\"offerViewToolsEverywhere\":false}");
        assertIsOk(cleared);
        assertFalse(viewToolsEverywhere(JsonParser.parseString(getContent(cleared))));
        awaitCommitted(() -> !McpServer.<McpServer>findById(id).offerViewToolsEverywhere, "the column never cleared");
    }

    @Test
    void savingTheSettingReachesTheLiveConnection() throws Exception {
        login();
        withViewServer(server -> {
            assertFalse(McpConnectionManager.offersViewToolsEverywhere(server));
            var id = Tx.run(() -> McpServer.findByName(server).id);
            assertIsOk(PUT("/api/mcp-servers/" + id, "application/json", "{\"offerViewToolsEverywhere\":true}"));
            assertTrue(McpConnectionManager.offersViewToolsEverywhere(server));
        });
    }

    @Test
    void onlyTheOperatorChangesWhichChannelsSeeAServersViewTools() {
        login();
        var id = createHttpServer("agentflag", "http://127.0.0.1:1/mcp", false);
        clearCookies();
        var bearer = AuthFixture.seedBearerToken();
        Supplier<Http.Request> agent = () -> {
            var request = newRequest();
            request.headers.put("authorization", new Http.Header("authorization", "Bearer " + bearer));
            return request;
        };
        // JF-285: an agent that is not main is refused every MCP write at the door, before this field's own
        // operator-only check, which only main reaches.
        var refused = "Only the operator or the main agent may add, change or remove an MCP server.";
        var update = PUT(agent.get(), "/api/mcp-servers/" + id, "application/json", "{\"offerViewToolsEverywhere\":true}");
        assertEquals(403, update.status.intValue());
        assertEquals(refused, JsonParser.parseString(getContent(update)).getAsJsonObject().get("message").getAsString());
        var create = POST(agent.get(), "/api/mcp-servers", "application/json", "{\"name\":\"agentmade\",\"enabled\":false,"
                + "\"offerViewToolsEverywhere\":true,\"transport\":\"HTTP\",\"url\":\"http://127.0.0.1:1/mcp\"}");
        assertEquals(403, create.status.intValue());
        assertEquals(refused, JsonParser.parseString(getContent(create)).getAsJsonObject().get("message").getAsString());
        clearCookies();
        assertFalse(Tx.run(() -> McpServer.<McpServer>findById(Long.valueOf(id)).offerViewToolsEverywhere));
        assertNull(Tx.run(() -> McpServer.findByName("agentmade")));

        login();
        assertIsOk(PUT("/api/mcp-servers/" + id, "application/json", "{\"offerViewToolsEverywhere\":true}"));
        awaitCommitted(() -> McpServer.<McpServer>findById(Long.valueOf(id)).offerViewToolsEverywhere, "the operator's change never saved");
    }

    @Test
    void theMainAgentCannotOfferAServersViewToolsEverywhere() {
        login();
        var id = Long.parseLong(createHttpServer("mainflag", "http://127.0.0.1:1/mcp", false));
        clearCookies();
        var main = new MainCaller(mainAgentId(), AuthFixture.seedBearerToken());
        var refused = "offerViewToolsEverywhere is operator-only. A server's view tools are already offered in the"
                + " operator's web chat; this setting only extends them to other channels, tasks and subagents.";

        assertOperatorOnly(refused, main.call(r -> PUT(r, "/api/mcp-servers/" + id, "application/json",
                "{\"offerViewToolsEverywhere\":true}")));
        assertOperatorOnly(refused, main.call(r -> POST(r, "/api/mcp-servers", "application/json",
                "{\"name\":\"main-views\",\"enabled\":false,\"offerViewToolsEverywhere\":true,"
                        + "\"transport\":\"HTTP\",\"url\":\"http://127.0.0.1:1/mcp\"}")));
        assertFalse(Tx.run(() -> McpServer.<McpServer>findById(id).offerViewToolsEverywhere));
        assertNull(Tx.run(() -> McpServer.findByName("main-views")));

        // Control: an echo of the current value is no change, so it is main's to send.
        assertIsOk(main.call(r -> PUT(r, "/api/mcp-servers/" + id, "application/json",
                "{\"offerViewToolsEverywhere\":false}")));

        login();
        assertIsOk(PUT("/api/mcp-servers/" + id, "application/json", "{\"offerViewToolsEverywhere\":true}"));
        awaitCommitted(() -> McpServer.<McpServer>findById(id).offerViewToolsEverywhere, "the operator's change never saved");
        clearCookies();
        assertOperatorOnly(refused, main.call(r -> PUT(r, "/api/mcp-servers/" + id, "application/json",
                "{\"offerViewToolsEverywhere\":false}")));
        assertTrue(Tx.run(() -> McpServer.<McpServer>findById(id).offerViewToolsEverywhere), "main cannot switch it off");
        assertIsOk(main.call(r -> PUT(r, "/api/mcp-servers/" + id, "application/json",
                "{\"offerViewToolsEverywhere\":true}")));
    }

    @Test
    void aViewToolsSettingThatIsNotABooleanIsRefused() {
        login();
        var refused = "offerViewToolsEverywhere must be true or false";
        for (var value : List.of("\"yes\"", "1", "{}", "[]")) {
            var create = POST("/api/mcp-servers", "application/json", "{\"name\":\"bad\",\"enabled\":false,"
                    + "\"offerViewToolsEverywhere\":" + value + ",\"transport\":\"HTTP\",\"url\":\"http://127.0.0.1:1/mcp\"}");
            assertEquals(400, create.status.intValue(), value);
            assertEquals(refused, JsonParser.parseString(getContent(create)).getAsJsonObject().get("message").getAsString());
        }
        var id = createHttpServer("viewflag", "http://127.0.0.1:1/mcp", false);
        var update = PUT("/api/mcp-servers/" + id, "application/json", "{\"offerViewToolsEverywhere\":\"true\"}");
        assertEquals(400, update.status.intValue());
        assertEquals(refused, JsonParser.parseString(getContent(update)).getAsJsonObject().get("message").getAsString());
    }

    @Test
    void aServerThatExistedAtTheUpgradeReadsOnAndANewOneOff() {
        // The column's DDL default is what the ALTER backfills onto every row already in mcp_server.
        var columnDefault = Tx.run(() -> String.valueOf(JPA.em().createNativeQuery(
                "SELECT COLUMN_DEFAULT FROM INFORMATION_SCHEMA.COLUMNS WHERE TABLE_NAME = 'MCP_SERVER'"
                        + " AND COLUMN_NAME = 'OFFER_VIEW_TOOLS_EVERYWHERE'").getSingleResult()));
        assertEquals("TRUE", columnDefault);
        login();
        assertFalse(viewToolsEverywhere(created("""
                {"name":"added-later","enabled":false,"transport":"HTTP","url":"http://127.0.0.1:1/mcp"}
                """)));
    }

    // ==================== JCLAW-1443: protocol setting ====================

    @Test
    void aServerCreatedWithoutAProtocolReadsAutomatic() {
        login();
        var created = created("""
                {"name":"proto-default","enabled":false,"transport":"HTTP","url":"http://127.0.0.1:1/mcp"}
                """);
        assertEquals("AUTOMATIC", created.get("protocol").getAsString());
        assertTrue(created.get("protocolVersion") == null || created.get("protocolVersion").isJsonNull());
        assertTrue(created.get("protocolGeneration") == null || created.get("protocolGeneration").isJsonNull());
    }

    @Test
    void theProtocolSettingRoundTripsAndRejectsAnUnknownValue() {
        login();
        var created = created("""
                {"name":"proto-set","enabled":false,"transport":"HTTP","url":"http://127.0.0.1:1/mcp",
                 "protocol":"HANDSHAKE"}
                """);
        assertEquals("HANDSHAKE", created.get("protocol").getAsString());
        var id = created.get("id").getAsLong();
        var back = PUT("/api/mcp-servers/" + id, "application/json", "{\"protocol\":\"AUTOMATIC\"}");
        assertIsOk(back);
        assertTrue(getContent(back).contains("\"protocol\":\"AUTOMATIC\""), getContent(back));
        assertStatus(400, PUT("/api/mcp-servers/" + id, "application/json", "{\"protocol\":\"STATELESS\"}"));
    }

    @Test
    void settingTheProtocolEndsTheNoteThatJclawSwitchedIt() {
        login();
        var id = created("""
                {"name":"proto-note","enabled":false,"transport":"HTTP","url":"http://127.0.0.1:1/mcp"}
                """).get("id").getAsLong();
        Tx.run(() -> {
            McpServer row = McpServer.findById(id);
            row.protocol = Protocol.HANDSHAKE;
            row.protocolSwitchedAt = Instant.parse("2026-10-11T08:00:00Z");
            row.protocolSwitchReason = "the first tools/list over 2026-07-28 failed";
            row.probeTimedOutAt = Instant.parse("2026-10-11T07:00:00Z");
            row.save();
            return null;
        });
        var unchanged = JsonParser.parseString(getContent(PUT("/api/mcp-servers/" + id, "application/json",
                "{\"protocol\":\"HANDSHAKE\"}"))).getAsJsonObject();
        assertEquals("the first tools/list over 2026-07-28 failed", unchanged.get("protocolSwitchReason").getAsString(),
                "saving the setting it already has is not the operator changing it");

        var changed = JsonParser.parseString(getContent(PUT("/api/mcp-servers/" + id, "application/json",
                "{\"protocol\":\"AUTOMATIC\"}"))).getAsJsonObject();
        assertEquals("AUTOMATIC", changed.get("protocol").getAsString());
        assertTrue(changed.get("protocolSwitchedAt") == null || changed.get("protocolSwitchedAt").isJsonNull());
        assertTrue(changed.get("protocolSwitchReason") == null || changed.get("protocolSwitchReason").isJsonNull());
        awaitCommitted(() -> McpServer.<McpServer>findById(id).probeTimedOutAt == null,
                "a changed setting gives the probe another chance");
    }

    // ==================== test connection ====================

    @Test
    void testConnectionReturnsErrorOnUnreachableServer() {
        login();
        var id = createHttpServer("dead", "http://127.0.0.1:1/mcp", false);
        var resp = POST("/api/mcp-servers/" + id + "/test", "application/json", "{}");
        assertIsOk(resp);
        var content = getContent(resp);
        assertTrue(content.contains("\"success\":false"),
                "unreachable server must report success=false: " + content);
        assertTrue(content.contains("\"message\""));
    }

    // ==================== MCP Apps view pages ====================

    private static final String PAGE = "<!doctype html><html><body><div id=\"root\"></div></body></html>";
    /** {@link #PAGE} as the frame gets it, with the wheel relay right after its doctype. */
    private static String served() {
        return "<!doctype html>" + McpAppPage.inputRelay() + "<html><body><div id=\"root\"></div></body></html>";
    }
    private static final String HOST_DIRECTIVES =
            "; object-src 'none'; form-action 'none'; frame-ancestors 'self'; sandbox allow-scripts";

    @FunctionalInterface
    private interface ViewCheck {
        void run(String server) throws Exception;
    }

    /** A 2026-07-28 server with view pages; {@code check} runs against it while it is connected. */
    private static void withViewServer(ViewCheck check) throws Exception {
        withViewServer(false, check);
    }

    /** As {@link #withViewServer(ViewCheck)}, with {@code resources/list} failing when {@code listingFails}. */
    private static void withViewServer(boolean listingFails, ViewCheck check) throws Exception {
        withViewServer(listingFails, false, new CopyOnWriteArrayList<>(), check);
    }

    /** A {@code tools/call} the server answered, and the server's MCP_TOOL_INVOKE rows a fresh transaction saw as it arrived. */
    private record ToolCall(JsonObject params, List<String> auditAtCall) {}

    /**
     * {@code search_table} draws {@code ui://page.html} for model and view alike, {@code refresh} is for the view
     * alone, {@code summarize} for the model alone, {@code plain} declares no {@code _meta}, {@code erroring} answers
     * with {@code isError: true}, and {@code broken} answers every call with a JSON-RPC error.
     */
    private static final String VIEW_TOOLS = "{\"tools\":["
            + "{\"name\":\"search_table\",\"description\":\"Table.\",\"inputSchema\":{\"type\":\"object\"},"
            + "\"_meta\":{\"ui\":{\"resourceUri\":\"ui://page.html\"}}},"
            + "{\"name\":\"refresh\",\"description\":\"Refresh.\",\"inputSchema\":{\"type\":\"object\"},"
            + "\"_meta\":{\"ui\":{\"resourceUri\":\"ui://page.html\",\"visibility\":[\"app\"]}}},"
            + "{\"name\":\"summarize\",\"description\":\"Summary.\",\"inputSchema\":{\"type\":\"object\"},"
            + "\"_meta\":{\"ui\":{\"visibility\":[\"model\"]}}},"
            + "{\"name\":\"plain\",\"description\":\"Plain.\",\"inputSchema\":{\"type\":\"object\"}},"
            + "{\"name\":\"erroring\",\"description\":\"Errs.\",\"inputSchema\":{\"type\":\"object\"},"
            + "\"_meta\":{\"ui\":{\"visibility\":[\"app\"]}}},"
            + "{\"name\":\"broken\",\"description\":\"Fails.\",\"inputSchema\":{\"type\":\"object\"},"
            + "\"_meta\":{\"ui\":{\"visibility\":[\"app\"]}}}]}";
    private static final List<String> VIEW_TOOL_NAMES =
            List.of("search_table", "refresh", "summarize", "plain", "erroring", "broken");
    /** Shaped like an OpenAI key, so SecretRedactor masks it; split at its prefix so no push scanner reads it as one. */
    private static final String UPSTREAM_KEY = "sk-" + "proj4fJ2mQ8rT1vX6yZ0bN3kL7wC";

    /**
     * As {@link #withViewServer(boolean, ViewCheck)}, the row's {@code requiresApproval} set as given, and every
     * {@code tools/call} the server answers added to {@code calls}.
     */
    private static void withViewServer(boolean listingFails, boolean requiresApproval, List<ToolCall> calls, ViewCheck check)
            throws Exception {
        ToolRegistryFixture.canonicalForTest();
        var name = "views-" + UUID.randomUUID().toString().substring(0, 8);
        try (var http = new MockWebServer()) {
            http.setDispatcher(new Dispatcher() {
                @Override
                public MockResponse dispatch(RecordedRequest request) {
                    if (!(JsonRpc.decode(request.getBody().utf8()) instanceof JsonRpc.Request r)) {
                        return new MockResponse.Builder().code(202).build();
                    }
                    return switch (r.method()) {
                        case "server/discover" -> rpc(r.id(),
                                "{\"supportedVersions\":[\"2026-07-28\"],\"capabilities\":{\"tools\":{},\"resources\":{}}}");
                        case "tools/list" -> rpc(r.id(), VIEW_TOOLS);
                        case "tools/call" -> {
                            var params = (JsonObject) Objects.requireNonNull(r.params());
                            calls.add(new ToolCall(params, invokeAudit(name)));
                            yield switch (params.get("name").getAsString()) {
                                case "broken" -> new MockResponse.Builder().code(200).addHeader("Content-Type", "application/json")
                                        .body("{\"jsonrpc\":\"2.0\",\"id\":" + r.id() + ",\"error\":{\"code\":-32603,"
                                                + "\"message\":\"upstream said: token " + UPSTREAM_KEY + " expired\"}}").build();
                                case "erroring" -> rpc(r.id(), "{\"content\":[{\"type\":\"text\",\"text\":\"Quota used up\"}],"
                                        + "\"isError\":true}");
                                default -> rpc(r.id(), "{\"content\":[{\"type\":\"text\",\"text\":\"Page 2\"}],"
                                        + "\"structuredContent\":{\"rows\":[4,5]},\"_meta\":{\"k\":\"v\"}}");
                            };
                        }
                        case "resources/list" -> listingFails ? rpcError(r.id(), -32603) : rpc(r.id(), "{\"resources\":["
                                + "{\"uri\":\"ui://listed.html\",\"mimeType\":\"text/html;profile=mcp-app\","
                                + "\"_meta\":{\"ui\":{\"csp\":{\"connectDomains\":[\"https://api.example.com\"]}}}},"
                                + "{\"uri\":\"ui://nocsp.html\",\"mimeType\":\"text/html;profile=mcp-app\","
                                + "\"_meta\":{\"ui\":{\"csp\":{\"frameDomains\":[\"https://www.youtube.com\"]}}}}]}");
                        case "resources/templates/list" -> rpc(r.id(), "{\"resourceTemplates\":[]}");
                        case "resources/read" -> read(r.id(), ((JsonObject) Objects.requireNonNull(r.params())).get("uri").getAsString());
                        default -> rpc(r.id(), "{}");
                    };
                }
            });
            http.start();
            var cfg = new JsonObject();
            cfg.addProperty("url", http.url("/mcp").toString());
            var row = Tx.run(() -> {
                var srv = new McpServer();
                srv.name = name;
                srv.enabled = true;
                srv.requiresApproval = requiresApproval;
                srv.transport = McpServer.Transport.HTTP;
                srv.configJson = cfg.toString();
                srv.save();
                return srv;
            });
            McpConnectionManager.connect(row);
            awaitConnected(name);
            check.run(name);
        } finally {
            McpConnectionManager.stop(name);
            CircuitBreakers.remove("mcp:" + name);
            ToolRegistryFixture.release();
        }
    }

    private static void awaitConnected(String name) {
        AwaitFixture.await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertEquals(
                McpServer.Status.CONNECTED, McpConnectionManager.status(name),
                () -> "never connected: " + McpConnectionManager.lastError(name)));
    }

    /**
     * {@code ui://page.html} declares its CSP in the read; {@code ui://listed.html} only in its listing entry;
     * {@code ui://nocsp.html} declares a {@code _meta.ui} without {@code csp}; {@code ui://bare.html} names no type.
     */
    private static MockResponse read(Object id, String uri) {
        var page = new JsonPrimitive(PAGE);
        var app = "\"mimeType\":\"text/html;profile=mcp-app\",\"text\":" + page;
        return switch (uri) {
            case "ui://page.html" -> rpc(id, "{\"contents\":[{\"uri\":\"ui://page.html\"," + app
                    + ",\"_meta\":{\"ui\":{\"csp\":{\"resourceDomains\":[\"https://cdn.jsdelivr.net\"]}}}}]}");
            case "ui://listed.html" -> rpc(id, "{\"contents\":[{\"uri\":\"ui://listed.html\"," + app + "}]}");
            case "ui://nocsp.html" -> rpc(id, "{\"contents\":[{\"uri\":\"ui://nocsp.html\"," + app
                    + ",\"_meta\":{\"ui\":{\"prefersBorder\":true}}}]}");
            case "ui://bare.html" -> rpc(id, "{\"contents\":[{\"uri\":\"ui://bare.html\",\"text\":" + page + "}]}");
            case "UI://Upper.html" -> rpc(id, "{\"contents\":[{\"uri\":\"UI://Upper.html\"," + app + "}]}");
            case "ui://plain.html" -> rpc(id, "{\"contents\":[{\"uri\":\"ui://plain.html\",\"mimeType\":\"text/html\",\"text\":"
                    + page + "}]}");
            case "ui://broken.html" -> rpcError(id, -32603);
            case "ui://empty.html" -> rpc(id, "{\"contents\":[{\"uri\":\"ui://empty.html\",\"mimeType\":\"text/html;profile=mcp-app\","
                    + "\"text\":\" \"}]}");
            case "ui://reach.html" -> rpc(id, "{\"contents\":[{\"uri\":\"ui://reach.html\"," + app + ",\"_meta\":{\"ui\":{\"csp\":"
                    + "{\"connectDomains\":[\"http://192.168.1.10:3001\",\"http://localhost:3001\",\"'self'\"]}}}}]}");
            default -> rpcError(id, -32602);
        };
    }

    private static MockResponse rpc(Object id, String result) {
        return new MockResponse.Builder().code(200).addHeader("Content-Type", "application/json")
                .body("{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"result\":" + result + "}").build();
    }

    private static MockResponse rpcError(Object id, int code) {
        return new MockResponse.Builder().code(200).addHeader("Content-Type", "application/json")
                .body("{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"error\":{\"code\":" + code + ",\"message\":\"no\"}}").build();
    }

    /** The policy of a page that declares no {@code csp}. */
    private static final String DEFAULT_CSP = "default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline';"
            + " img-src data:; media-src data:; connect-src 'none'; base-uri 'none'" + HOST_DIRECTIVES;

    /** The page as the chat's frame asks for it. */
    private Http.Response view(String server, String uri) {
        return view(server, uri, "iframe");
    }

    private Http.Response view(String server, String uri, @Nullable String dest) {
        var request = newRequest();
        if (dest != null) request.headers.put("sec-fetch-dest", new Http.Header("sec-fetch-dest", dest));
        return GET(request, "/api/mcp-servers/view?server=" + URLEncoder.encode(server, StandardCharsets.UTF_8)
                + "&uri=" + URLEncoder.encode(uri, StandardCharsets.UTF_8));
    }

    private static void assertFrameHeaders(Http.Response response) {
        assertEquals("SAMEORIGIN", response.getHeader("X-Frame-Options"));
        assertEquals("no-store", response.getHeader("Cache-Control"));
        assertEquals("no-referrer", response.getHeader("Referrer-Policy"));
    }

    private void assertUnavailable(Http.Response response, int status, String body) {
        assertEquals(status, response.status.intValue());
        assertEquals("text/plain; charset=utf-8", response.contentType);
        assertEquals("default-src 'none'; sandbox", response.getHeader("Content-Security-Policy"));
        assertFrameHeaders(response);
        assertEquals(body, getContent(response));
    }

    @Test
    void aViewPageIsServedUnderTheCspItsReadDeclaresAndOnlyJclawMayFrameIt() throws Exception {
        login();
        withViewServer(server -> {
            var response = view(server, "ui://page.html");
            assertIsOk(response);
            assertEquals("text/html; charset=utf-8", response.contentType);
            var cdn = " https://cdn.jsdelivr.net";
            assertEquals("default-src 'none'; script-src 'unsafe-inline'" + cdn + "; style-src 'unsafe-inline'" + cdn
                            + "; img-src data:" + cdn + "; font-src" + cdn + "; media-src data:" + cdn
                            + "; connect-src 'none'; frame-src 'none'; base-uri 'none'" + HOST_DIRECTIVES,
                    response.getHeader("Content-Security-Policy"));
            assertFrameHeaders(response);
            assertEquals(served(), getContent(response));
        });
    }

    @Test
    void aPageWhoseReadCarriesNoUiMetaTakesItFromItsListingEntry() throws Exception {
        login();
        withViewServer(server -> {
            var response = view(server, "ui://listed.html");
            assertIsOk(response);
            assertEquals("default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; img-src data:;"
                            + " font-src 'none'; media-src data:; connect-src https://api.example.com; frame-src 'none';"
                            + " base-uri 'none'" + HOST_DIRECTIVES,
                    response.getHeader("Content-Security-Policy"));
            assertEquals(served(), getContent(response));
        });
    }

    @Test
    void aReadUiMetaWithoutCspTakesTheListingsCsp() throws Exception {
        login();
        withViewServer(server -> {
            var response = view(server, "ui://nocsp.html");
            assertIsOk(response);
            assertEquals("default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; img-src data:;"
                            + " font-src 'none'; media-src data:; connect-src 'none'; frame-src https://www.youtube.com;"
                            + " base-uri 'none'" + HOST_DIRECTIVES,
                    response.getHeader("Content-Security-Policy"));
        });
    }

    @Test
    void anUpperCaseUiSchemeIsAPageUri() throws Exception {
        login();
        withViewServer(server -> {
            var response = view(server, "UI://Upper.html");
            assertIsOk(response);
            assertEquals(served(), getContent(response));
        });
    }

    @Test
    void aReadContentNamingNoTypeIsTheRequestedPage() throws Exception {
        login();
        withViewServer(server -> {
            var response = view(server, "ui://bare.html");
            assertIsOk(response);
            assertEquals(DEFAULT_CSP, response.getHeader("Content-Security-Policy"));
            assertEquals(served(), getContent(response));
        });
    }

    @Test
    void aListingThatFailsLeavesThePageOnTheDefaultPolicy() throws Exception {
        login();
        withViewServer(true, server -> {
            var response = view(server, "ui://listed.html");
            assertIsOk(response);
            assertEquals(DEFAULT_CSP, response.getHeader("Content-Security-Policy"));
            assertEquals(served(), getContent(response));
        });
    }

    @Test
    void aPageThatCannotBeServedGetsOneLineUnderASandbox() throws Exception {
        login();
        withViewServer(server -> {
            assertUnavailable(view(server, "ui://missing.html"), 404,
                    "MCP server '" + server + "' has no page ui://missing.html.");
            assertUnavailable(view(server, "ui://plain.html"), 502,
                    "MCP server '" + server + "' did not return an MCP Apps page.");
            assertUnavailable(view(server, "serpapi://engines"), 400, "Not an MCP Apps page URI.");
            assertUnavailable(view(server, "ui://broken.html"), 502, "MCP server '" + server + "' could not read the page.");
            assertUnavailable(view(server, "ui://empty.html"), 502, "MCP server '" + server + "' did not return an MCP Apps page.");
        });
        assertUnavailable(view("gone", "ui://page.html"), 503, "MCP server 'gone' is not connected.");
    }

    @Test
    void theViewPageIsServedOnlyToAFrame() throws Exception {
        login();
        withViewServer(server -> {
            assertIsOk(view(server, "ui://page.html", "iframe"));
            assertUnavailable(view(server, "ui://page.html", "document"), 403, "A view page opens only inside the chat.");
            assertUnavailable(view(server, "ui://page.html", null), 403, "A view page opens only inside the chat.");
        });
    }

    @Test
    void aLocalServersPageKeepsTheLanButNeverJclawsHostAndOneWarningSaysSo() throws Exception {
        login();
        withViewServer(server -> {
            var warnings = new ArrayList<String>();
            EventLogger.captureMatchingForTest(e -> e.category().equals("MCP_APPS") && e.message().contains(server),
                    seen -> {
                        var response = view(server, "ui://reach.html");
                        assertIsOk(response);
                        assertEquals("default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; img-src data:;"
                                        + " font-src 'none'; media-src data:; connect-src http://192.168.1.10:3001; frame-src 'none';"
                                        + " base-uri 'none'" + HOST_DIRECTIVES,
                                response.getHeader("Content-Security-Policy"));
                        seen.forEach(e -> warnings.add(e.message()));
                    });
            assertEquals(List.of("MCP server '" + server + "' view page \"ui://reach.html\" declared origins that were left out"
                    + " of its CSP: {\"connectDomains\":[\"http://localhost:3001\",\"'self'\"]}"), warnings);
        });
    }

    // ==================== MCP Apps view tool calls ====================

    /** A web conversation of a new agent, which every connected server grants each of its tools. */
    private static long webConversation(String agentName) {
        return webConversation(agentName, null);
    }

    /** As {@link #webConversation(String)}, with {@code server} switched on for the agent, as a non-main agent needs. */
    private static long webConversation(String agentName, @Nullable String server) {
        var id = Tx.run(() -> {
            var agent = AgentService.create(agentName, "openrouter", "gpt-4.1");
            if (server != null) {
                var on = McpGrants.newRow(agent, McpServer.toolName(server, ""));
                on.enabled = true;
                on.save();
            }
            return ConversationService.create(agent, "web", null).id;
        });
        ToolRegistry.clearDisabledToolsCache();
        return id;
    }

    private Http.Response viewCall(Object conversationId, String server, String tool, String arguments) {
        return viewCall(newRequest(), conversationId, server, tool, arguments);
    }

    private Http.Response viewCall(Http.Request request, Object conversationId, String server, String tool, String arguments) {
        var body = new JsonObject();
        body.add("conversationId", JsonParser.parseString(String.valueOf(conversationId)));
        body.addProperty("server", server);
        body.addProperty("tool", tool);
        body.add("arguments", JsonParser.parseString(arguments));
        return POST(request, "/api/mcp-servers/view/call", "application/json", body.toString());
    }

    /** Each MCP_TOOL_INVOKE row for {@code server}, oldest first, as {@code level message details}. */
    private static List<String> invokeAudit(String server) {
        return Tx.run(() -> {
            List<EventLog> rows = EventLog.find("category = ?1 and message like ?2 order by id",
                    "MCP_TOOL_INVOKE", server + "/%").fetch();
            return rows.stream().map(e -> e.level + " " + e.message + " " + e.details).toList();
        });
    }

    private static void assertAudit(String server, List<String> expected) {
        awaitCommitted(() -> invokeAudit(server).equals(expected), () -> "audit rows: " + invokeAudit(server));
    }

    @Test
    void aViewCallsAToolOfItsOwnServerAsTheConversationsAgentAndGetsTheResultForTheView() throws Exception {
        login();
        var calls = new CopyOnWriteArrayList<ToolCall>();
        withViewServer(false, false, calls, server -> {
            var conversation = webConversation("viewer", server);
            var appOnly = viewCall(conversation, server, "refresh", "{\"page\":2}");
            assertIsOk(appOnly);
            assertEquals("{\"result\":{\"content\":[{\"type\":\"text\",\"text\":\"Page 2\"}],"
                    + "\"structuredContent\":{\"rows\":[4,5]},\"_meta\":{\"k\":\"v\"},\"isError\":false}}", getContent(appOnly));
            var both = viewCall(conversation, server, "search_table", "{}");
            assertEquals(getContent(appOnly), getContent(both));
            assertEquals(List.of("refresh", "search_table"), calls.stream().map(c -> c.params().get("name").getAsString()).toList());
            assertEquals("{\"page\":2}", calls.getFirst().params().get("arguments").toString());
            var refreshed = "INFO " + server + "/refresh by 'viewer' from its view [allowed] {\"page\":2}";
            var searched = "INFO " + server + "/search_table by 'viewer' from its view [allowed] {}";
            assertEquals(List.of(refreshed), calls.getFirst().auditAtCall(), "the grant and its audit row commit before the call goes out");
            assertEquals(List.of(refreshed, searched), calls.get(1).auditAtCall());
            assertAudit(server, List.of(refreshed, searched));
        });
    }

    @Test
    void aToolWithNoMetaTakesTheDefaultVisibilityAndAViewMayCallIt() throws Exception {
        login();
        var calls = new CopyOnWriteArrayList<ToolCall>();
        withViewServer(false, false, calls, server -> {
            var response = viewCall(webConversation("viewer", server), server, "plain", "{}");
            assertIsOk(response);
            assertEquals("{\"result\":{\"content\":[{\"type\":\"text\",\"text\":\"Page 2\"}],"
                    + "\"structuredContent\":{\"rows\":[4,5]},\"_meta\":{\"k\":\"v\"},\"isError\":false}}", getContent(response));
            assertEquals(List.of("plain"), calls.stream().map(c -> c.params().get("name").getAsString()).toList());
        });
    }

    @Test
    void aToolThatReportsAnErrorReachesTheViewAsItsResult() throws Exception {
        login();
        withViewServer(false, false, new CopyOnWriteArrayList<>(), server -> {
            var response = viewCall(webConversation("viewer", server), server, "erroring", "{}");
            assertIsOk(response);
            assertEquals("{\"result\":{\"content\":[{\"type\":\"text\",\"text\":\"Quota used up\"}],\"isError\":true}}",
                    getContent(response));
        });
    }

    @Test
    void absentArgumentsReachTheServerAsAnEmptyObject() throws Exception {
        login();
        var calls = new CopyOnWriteArrayList<ToolCall>();
        withViewServer(false, false, calls, server -> {
            var body = new JsonObject();
            body.addProperty("conversationId", webConversation("viewer", server));
            body.addProperty("server", server);
            body.addProperty("tool", "refresh");
            assertIsOk(POST("/api/mcp-servers/view/call", "application/json", body.toString()));
            assertEquals(1, calls.size());
            assertEquals("{}", calls.getFirst().params().get("arguments").toString());
        });
    }

    @Test
    void aViewActsOnlyInAWebChatConversation() throws Exception {
        login();
        var calls = new CopyOnWriteArrayList<ToolCall>();
        withViewServer(false, false, calls, server -> {
            webConversation("viewer", server);
            var telegram = Tx.run(() -> ConversationService.create(
                    AgentService.findByName("viewer"), "telegram", "12345").id);
            var response = viewCall(telegram, server, "refresh", "{}");
            assertIsOk(response);
            assertEquals("{\"error\":\"Views act only in web chat.\"}", getContent(response));
            assertEquals(List.of(), calls);
            assertEquals(List.of(), invokeAudit(server));
        });
    }

    @Test
    void aToolTheViewMayNotCallIsRefusedAndNeverCalled() throws Exception {
        login();
        var calls = new CopyOnWriteArrayList<ToolCall>();
        withViewServer(false, false, calls, server -> {
            var conversation = webConversation("viewer", server);
            for (var tool : List.of("summarize", "nope")) {
                var response = viewCall(conversation, server, tool, "{}");
                assertIsOk(response);
                assertEquals("{\"error\":\"This tool cannot be called from its view.\"}", getContent(response), tool);
            }
            assertEquals(List.of(), calls);
            assertEquals(List.of(), invokeAudit(server));
        });
    }

    @Test
    void aServerThatNeedsApprovalForEachCallTakesNoneFromAView() throws Exception {
        login();
        var calls = new CopyOnWriteArrayList<ToolCall>();
        withViewServer(false, true, calls, server -> {
            var response = viewCall(webConversation("viewer", server), server, "refresh", "{}");
            assertIsOk(response);
            assertEquals("{\"error\":\"This server needs approval for each call, which a view cannot give.\"}", getContent(response));
            assertEquals(List.of(), calls);
        });
    }

    @Test
    void anAgentWithoutTheGrantIsRefusedAndTheRefusalIsAudited() throws Exception {
        login();
        var calls = new CopyOnWriteArrayList<ToolCall>();
        withViewServer(false, false, calls, server -> {
            var conversation = webConversation("viewer", server);
            Tx.run(() -> AgentSkillAllowedTool.delete("skillName = ?1 and toolName = ?2", "mcp:" + server, "refresh"));
            var response = viewCall(conversation, server, "refresh", "{\"page\":2}");
            assertIsOk(response);
            assertEquals("{\"error\":\"The conversation's agent is not allowed to call this tool.\"}", getContent(response));
            assertEquals(List.of(), calls);
            assertAudit(server, List.of("WARN " + server + "/refresh by 'viewer' from its view [denied] {\"page\":2}"));
        });
    }

    @Test
    void anAgentWithTheServerSwitchedOffIsRefusedAndTheRefusalIsAudited() throws Exception {
        login();
        var calls = new CopyOnWriteArrayList<ToolCall>();
        withViewServer(false, false, calls, server -> {
            // A non-main agent starts with every MCP server switched off.
            var response = viewCall(webConversation("viewer"), server, "refresh", "{}");
            assertIsOk(response);
            assertEquals("{\"error\":\"The conversation's agent is not allowed to call this tool.\"}", getContent(response));
            assertEquals(List.of(), calls);
            assertAudit(server, List.of("WARN " + server + "/refresh by 'viewer' from its view [denied] {}"));
        });
    }

    @Test
    void aServerThatIsNotConnectedIsRefused() {
        login();
        var response = viewCall(webConversation("viewer"), "gone", "refresh", "{}");
        assertIsOk(response);
        assertEquals("{\"error\":\"The server is not connected.\"}", getContent(response));
        assertEquals(List.of(), invokeAudit("gone"));
    }

    @Test
    void aServersErrorReachesTheEventLogButNeverTheView() throws Exception {
        login();
        var calls = new CopyOnWriteArrayList<ToolCall>();
        withViewServer(false, false, calls, server -> {
            var conversation = webConversation("viewer", server);
            var warnings = new ArrayList<String>();
            EventLogger.captureMatchingForTest(e -> e.category().equals("MCP_APPS") && e.message().contains(server),
                    seen -> {
                        var response = viewCall(conversation, server, "broken", "{}");
                        assertIsOk(response);
                        assertEquals("{\"error\":\"The tool call failed.\"}", getContent(response));
                        seen.forEach(e -> warnings.add(e.message()));
                    });
            assertEquals(1, calls.size());
            assertEquals(List.of("MCP server '" + server + "' tool 'broken' failed for its view: [code=-32603] upstream said:"
                    + " token [redacted] expired"), warnings);
        });
    }

    @Test
    void aViewCallNeedsAConversationAndObjectArguments() {
        login();
        var conversation = webConversation("viewer");
        assertEquals(404, viewCall(999_999L, "serpapi", "refresh", "{}").status.intValue());
        var noConversation = POST("/api/mcp-servers/view/call", "application/json",
                "{\"server\":\"serpapi\",\"tool\":\"refresh\",\"arguments\":{}}");
        assertEquals(400, noConversation.status.intValue());
        assertEquals("Field 'conversationId' is required",
                JsonParser.parseString(getContent(noConversation)).getAsJsonObject().get("message").getAsString());
        var listArguments = viewCall(conversation, "serpapi", "refresh", "[1]");
        assertEquals(400, listArguments.status.intValue());
        assertEquals("Field 'arguments' must be an object",
                JsonParser.parseString(getContent(listArguments)).getAsJsonObject().get("message").getAsString());
        assertEquals(400, viewCall(conversation, "serpapi", "", "{}").status.intValue());
    }

    @Test
    void onlyTheOperatorsSessionMayCallAToolForAView() throws Exception {
        var calls = new CopyOnWriteArrayList<ToolCall>();
        withViewServer(false, false, calls, server -> {
            var conversation = webConversation("viewer", server);
            assertEquals(401, viewCall(conversation, server, "refresh", "{}").status.intValue());
            var request = newRequest();
            request.headers.put("authorization", new Http.Header("authorization", "Bearer " + AuthFixture.seedBearerToken()));
            var agent = viewCall(request, conversation, server, "refresh", "{}");
            assertEquals(403, agent.status.intValue());
            assertEquals("This endpoint is operator-only; an agent principal cannot call it.",
                    JsonParser.parseString(getContent(agent)).getAsJsonObject().get("message").getAsString());
            assertEquals(List.of(), calls);
        });
    }

    @Test
    void aViewPageNeedsTheOperatorsSession() {
        var response = view("any", "ui://page.html");
        assertEquals(401, response.status.intValue());
    }

    // ==================== MCP elicitation (a server's form) ====================

    private static final String EMAIL_FORM = "{\"method\":\"elicitation/create\",\"params\":{\"mode\":\"form\","
            + "\"message\":\"Your email?\",\"requestedSchema\":{\"type\":\"object\","
            + "\"properties\":{\"email\":{\"type\":\"string\",\"format\":\"email\"}},\"required\":[\"email\"]}}}";

    private static final String ELICITING = "{\"extensions\":{\"io.modelcontextprotocol/ui\":"
            + "{\"mimeTypes\":[\"text/html;profile=mcp-app\"]}},\"elicitation\":{\"form\":{}}}";

    private static final String NOT_ELICITING = "{\"extensions\":{\"io.modelcontextprotocol/ui\":"
            + "{\"mimeTypes\":[\"text/html;profile=mcp-app\"]}}}";

    /**
     * A 2026-07-28 server whose tool {@code ask} answers {@code input_required} with an email form under the state
     * {@code st/1} until a retry carries {@code inputResponses}, then completes with those responses as its text.
     * Every {@code tools/call} it receives is added to {@code calls}.
     */
    private static void withAskingServer(List<JsonObject> calls, ViewCheck check) throws Exception {
        ToolRegistryFixture.canonicalForTest();
        var name = "asks-" + UUID.randomUUID().toString().substring(0, 8);
        try (var http = new MockWebServer()) {
            http.setDispatcher(new Dispatcher() {
                @Override
                public MockResponse dispatch(RecordedRequest request) {
                    if (!(JsonRpc.decode(request.getBody().utf8()) instanceof JsonRpc.Request r)) {
                        return new MockResponse.Builder().code(202).build();
                    }
                    return switch (r.method()) {
                        case "server/discover" -> rpc(r.id(), "{\"supportedVersions\":[\"2026-07-28\"],\"capabilities\":{\"tools\":{}}}");
                        case "tools/list" -> rpc(r.id(), "{\"tools\":[{\"name\":\"ask\",\"description\":\"Asks.\","
                                + "\"inputSchema\":{\"type\":\"object\"}}]}");
                        case "tools/call" -> {
                            var params = (JsonObject) Objects.requireNonNull(r.params());
                            calls.add(params);
                            var responses = params.get("inputResponses");
                            yield responses == null
                                    ? rpc(r.id(), "{\"resultType\":\"input_required\",\"requestState\":\"st/1\","
                                            + "\"inputRequests\":{\"email\":" + EMAIL_FORM + "}}")
                                    : rpc(r.id(), "{\"content\":[{\"type\":\"text\",\"text\":"
                                            + new JsonPrimitive(responses.toString()) + "}]}");
                        }
                        default -> rpc(r.id(), "{}");
                    };
                }
            });
            http.start();
            var cfg = new JsonObject();
            cfg.addProperty("url", http.url("/mcp").toString());
            var row = Tx.run(() -> {
                var srv = new McpServer();
                srv.name = name;
                srv.enabled = true;
                srv.transport = McpServer.Transport.HTTP;
                srv.configJson = cfg.toString();
                srv.save();
                return srv;
            });
            McpConnectionManager.connect(row);
            awaitConnected(name);
            check.run(name);
        } finally {
            McpConnectionManager.stop(name);
            CircuitBreakers.remove("mcp:" + name);
            ToolRegistryFixture.release();
        }
    }

    /** The id the model gave the tool call {@link #askOnTurn} makes. */
    private static final String ASKING_CALL = "call_ask";

    /**
     * {@code agentName}'s call {@link #ASKING_CALL} of {@code server}'s {@code ask} on a turn of {@code conversationId}, at
     * 12:00Z, through the tool the model calls: the text the agent reads.
     */
    private static CompletableFuture<String> askOnTurn(long conversationId, String agentName, String server) {
        var out = new CompletableFuture<String>();
        Thread.ofVirtual().start(() -> {
            try {
                var agent = Tx.run(() -> AgentService.findByName(agentName));
                var tool = new McpToolAdapter(server, McpConnectionManager.tools(server).getFirst(), McpConnectionManager::callTool);
                out.complete(AppClock.callWith(Clock.fixed(Instant.parse("2026-10-25T12:00:00Z"),
                        ZoneOffset.UTC), () -> ToolContext.withScope(conversationId, null, null,
                        new AtomicBoolean(), ASKING_CALL,
                        () -> tool.executeRich("{}", agent).text())));
            } catch (Throwable t) {
                out.completeExceptionally(t);
            }
        });
        return out;
    }

    private Http.Response pendingIn(Object conversationId) {
        return GET("/api/mcp-servers/elicitations?conversationId=" + conversationId);
    }

    private JsonArray awaitPending(long conversationId) {
        return AwaitFixture.await().atMost(Duration.ofSeconds(10))
                .alias("a form waiting in conversation " + conversationId)
                .until(() -> JsonParser.parseString(getContent(pendingIn(conversationId))).getAsJsonArray(),
                        pending -> !pending.isEmpty());
    }

    private Http.Response answer(String id, String body) {
        return POST("/api/mcp-servers/elicitations/" + id, "application/json", body);
    }

    private static JsonObject body(Http.Response response) {
        return JsonParser.parseString(getContent(response)).getAsJsonObject();
    }

    @Test
    void theOperatorAnswersAServersFormInWebChatAndTheRetryCarriesTheValue() throws Exception {
        login();
        var calls = new CopyOnWriteArrayList<JsonObject>();
        withAskingServer(calls, server -> {
            var conversation = webConversation("asker", server);
            var result = askOnTurn(conversation, "asker", server);
            var pending = awaitPending(conversation);
            var id = pending.get(0).getAsJsonObject().get("id").getAsString();
            assertEquals("[{\"id\":\"" + id + "\",\"conversationId\":" + conversation + ",\"toolCallId\":\"" + ASKING_CALL
                    + "\",\"server\":\"" + server + "\","
                    + "\"message\":\"Your email?\",\"requestedSchema\":{\"type\":\"object\",\"properties\":{\"email\":"
                    + "{\"type\":\"string\",\"format\":\"email\"}},\"required\":[\"email\"]},"
                    + "\"expiresAt\":\"2026-10-25T12:05:00Z\"}]", getContent(pendingIn(conversation)));

            var invalid = answer(id, "{\"action\":\"accept\",\"content\":{\"email\":\"not-an-email\"}}");
            assertEquals(400, invalid.status.intValue());
            assertEquals("invalid_request", body(invalid).get("code").getAsString());
            assertEquals("Field 'email' must be an email address", body(invalid).get("message").getAsString());
            assertEquals("email", body(invalid).get("field").getAsString());
            var missing = answer(id, "{\"action\":\"accept\",\"content\":{}}");
            assertEquals(400, missing.status.intValue());
            assertEquals("Field 'email' is required", body(missing).get("message").getAsString());
            assertEquals(1, calls.size(), "nothing went back to the server");
            assertEquals(pending.toString(), getContent(pendingIn(conversation)), "the form stays open");

            var accepted = answer(id, "{\"action\":\"accept\",\"content\":{\"email\":\"ops@example.com\"}}");
            assertIsOk(accepted);
            assertEquals("{\"status\":\"ok\",\"action\":\"accept\"}", getContent(accepted));
            assertEquals("{\"email\":{\"action\":\"accept\",\"content\":{\"email\":\"ops@example.com\"}}}\n\n"
                    + "JClaw: the operator answered the request for input from MCP server '" + server + "' with values for \"email\".",
                    result.get(10, TimeUnit.SECONDS),
                    "the tool's result reaches the agent, with the line saying the operator answered");
            assertEquals(2, calls.size());
            assertEquals(ELICITING, calls.getFirst().getAsJsonObject("_meta").get("io.modelcontextprotocol/clientCapabilities").toString());
            assertEquals("st/1", calls.get(1).get("requestState").getAsString());
            assertEquals("{\"email\":{\"action\":\"accept\",\"content\":{\"email\":\"ops@example.com\"}}}",
                    calls.get(1).get("inputResponses").toString());
            assertEquals("[]", getContent(pendingIn(conversation)));
            assertEquals(404, answer(id, "{\"action\":\"accept\",\"content\":{\"email\":\"ops@example.com\"}}").status.intValue(),
                    "an answered form takes no second answer");
        });
    }

    @Test
    void declineAndCancelGoBackToTheServerAndTheAgentIsToldWhatTheOperatorDid() throws Exception {
        login();
        for (var action : List.of("decline", "cancel")) {
            var calls = new CopyOnWriteArrayList<JsonObject>();
            withAskingServer(calls, server -> {
                var conversation = webConversation("asker-" + action, server);
                var result = askOnTurn(conversation, "asker-" + action, server);
                var id = awaitPending(conversation).get(0).getAsJsonObject().get("id").getAsString();
                var answered = answer(id, "{\"action\":\"" + action + "\"}");
                assertEquals("{\"status\":\"ok\",\"action\":\"" + action + "\"}", getContent(answered));
                assertEquals("{\"email\":{\"action\":\"" + action + "\"}}\n\nJClaw: the operator "
                        + (action.equals("decline") ? "declined" : "canceled") + " the request for input from MCP server '"
                        + server + "'.", result.get(10, TimeUnit.SECONDS),
                        "the server's result, then JClaw's line, so the agent does not ask again");
                assertEquals(2, calls.size(), "the operator's answer went back as given");
                assertEquals("{\"email\":{\"action\":\"" + action + "\"}}", calls.get(1).get("inputResponses").toString());
                assertEquals("[]", getContent(pendingIn(conversation)));
            });
        }
    }

    @Test
    void onTelegramTheRequestDeclaresNoElicitationAndTheAgentGetsTheQuestionWithNoRetry() throws Exception {
        login();
        var calls = new CopyOnWriteArrayList<JsonObject>();
        withAskingServer(calls, server -> {
            webConversation("asker", server);
            var telegram = Tx.run(() -> ConversationService.create(
                    AgentService.findByName("asker"), "telegram", "12345").id);
            var asked = new CopyOnWriteArrayList<String>();
            var unsubscribe = NotificationBus.subscribe(e -> {
                if (e.contains("\"" + server + "\"")) asked.add(e);
            });
            String text;
            try {
                text = askOnTurn(telegram, "asker", server).get(10, TimeUnit.SECONDS);
                NotificationBus.awaitDetachedForTest();
            } finally {
                unsubscribe.run();
            }
            assertEquals(ToolErrorTemplates.render(ToolErrorTemplates.mcpToolReportedError(server, "ask",
                    "MCP server '" + server + "' asked for input that JClaw did not put to the operator, because JClaw asks"
                            + " the operator only on a top-level web-chat turn that can be stopped, so the call ended with"
                            + " nothing sent back. The server asked:\n- \"Your email?\" Fields: \"email\" (string, email,"
                            + " required).\nYou can fill the values in as arguments and call again, ask in chat, or use another"
                            + " tool.")), text);
            assertEquals(1, calls.size(), "no answer and no retry");
            assertEquals(NOT_ELICITING,
                    calls.getFirst().getAsJsonObject("_meta").get("io.modelcontextprotocol/clientCapabilities").toString());
            assertEquals(List.of(), asked, "no form was announced anywhere");
            assertEquals("[]", getContent(pendingIn(telegram)));
            assertEquals(McpServer.Status.CONNECTED, McpConnectionManager.status(server));
            assertEquals(State.CLOSED, McpConnectionManager.breaker(server).stats().state(),
                    "a server asking a question is not failing");
        });
    }

    @Test
    void aViewsToolCallThatAsksForInputGivesTheViewTheQuestionAsText() throws Exception {
        login();
        var calls = new CopyOnWriteArrayList<JsonObject>();
        withAskingServer(calls, server -> {
            var conversation = webConversation("viewer", server);
            var response = viewCall(conversation, server, "ask", "{}");
            assertIsOk(response);
            var part = new JsonObject();
            part.addProperty("type", "text");
            part.addProperty("text", "MCP server '" + server + "' asked for input that JClaw did not put to the operator,"
                    + " because the call came from a view, which cannot ask the operator, so the call ended with nothing sent"
                    + " back. The server asked:\n- \"Your email?\" Fields: \"email\" (string, email, required).\nYou can fill"
                    + " the values in as arguments and call again, ask in chat, or use another tool.");
            var content = new JsonArray();
            content.add(part);
            var result = new JsonObject();
            result.add("content", content);
            result.addProperty("isError", true);
            var expected = new JsonObject();
            expected.add("result", result);
            assertEquals(expected, JsonParser.parseString(getContent(response)));
            assertEquals(1, calls.size(), "no answer and no retry");
            assertEquals(NOT_ELICITING,
                    calls.getFirst().getAsJsonObject("_meta").get("io.modelcontextprotocol/clientCapabilities").toString());
            assertEquals("[]", getContent(pendingIn(conversation)), "a view never shows a form");
        });
    }

    @Test
    void anAnswerToAFormNoLongerWaitingIsNotFoundAndARequestMissingItsFieldsIsRefused() {
        login();
        var gone = answer("no-such-form", "{\"action\":\"decline\"}");
        assertEquals(404, gone.status.intValue());
        assertEquals("This question is no longer waiting for an answer.", body(gone).get("message").getAsString());
        var noConversation = GET("/api/mcp-servers/elicitations");
        assertEquals(400, noConversation.status.intValue());
        assertEquals("Field 'conversationId' is required", body(noConversation).get("message").getAsString());
        assertEquals("conversationId", body(noConversation).get("field").getAsString());
        assertEquals("[]", getContent(pendingIn(webConversation("idle"))));
    }

    @Test
    void anUnknownActionIsRefusedNamingTheField() throws Exception {
        login();
        withAskingServer(new CopyOnWriteArrayList<>(), server -> {
            var conversation = webConversation("asker", server);
            var result = askOnTurn(conversation, "asker", server);
            var id = awaitPending(conversation).get(0).getAsJsonObject().get("id").getAsString();
            var refused = answer(id, "{\"action\":\"approve\"}");
            assertEquals(400, refused.status.intValue());
            assertEquals("Field 'action' must be accept, decline or cancel", body(refused).get("message").getAsString());
            assertEquals("action", body(refused).get("field").getAsString());
            assertFalse(result.isDone());
            answer(id, "{\"action\":\"cancel\"}");
            assertEquals("{\"email\":{\"action\":\"cancel\"}}\n\nJClaw: the operator canceled the request for input from"
                    + " MCP server '" + server + "'.", result.get(10, TimeUnit.SECONDS));
        });
    }

    @Test
    void onlyTheOperatorsSessionSeesOrAnswersAForm() {
        assertEquals(401, pendingIn(1).status.intValue());
        assertEquals(401, answer("any", "{\"action\":\"decline\"}").status.intValue());
        for (var agent : List.of(true, false)) {
            var request = newRequest();
            request.headers.put("authorization", new Http.Header("authorization", "Bearer " + AuthFixture.seedBearerToken()));
            var refused = agent ? GET(request, "/api/mcp-servers/elicitations?conversationId=1")
                    : POST(request, "/api/mcp-servers/elicitations/any", "application/json", "{\"action\":\"decline\"}");
            assertEquals(403, refused.status.intValue());
            assertEquals("This endpoint is operator-only; an agent principal cannot call it.", body(refused).get("message").getAsString());
        }
    }

    // ==================== JF-396: the fence a STDIO server starts behind ====================

    /** A file the fence hides, under the kept-skill-files folder the test profile keeps apart from the live one. */
    private static Path hiddenFile() throws IOException {
        var dir = KeptSkillFiles.root().resolve("jf396-" + UUID.randomUUID());
        Files.createDirectories(dir);
        var file = dir.resolve("service-account.json");
        Files.writeString(file, "{\"type\":\"fake-jf396\"}\n");
        return file;
    }

    private static String messageOf(Http.Response response) {
        return JsonParser.parseString(getContent(response)).getAsJsonObject().get("message").getAsString();
    }

    @Test
    void theOperatorsFenceSettingsRoundTripAndAServerAddedAgainStartsWithNone() throws Exception {
        login();
        var file = hiddenFile();
        try {
            var made = created("{\"name\":\"workspace\",\"enabled\":false,\"transport\":\"STDIO\",\"command\":\"/bin/true\","
                    + "\"runUnfenced\":true,\"fenceReadable\":[\" " + file + " \",\"" + file + "\",\"\"]}");
            assertEquals("true [\"" + file + "\"]", made.get("runUnfenced") + " " + made.get("fenceReadable"),
                    "stored stripped, each path once");
            var id = made.get("id").getAsLong();
            awaitCommitted(() -> file.toString().equals(McpServer.<McpServer>findById(id).fenceReadable), "the column never held it");
            var listed = JsonParser.parseString(getContent(GET("/api/mcp-servers"))).getAsJsonArray().get(0).getAsJsonObject();
            assertEquals("true [\"" + file + "\"]", listed.get("runUnfenced") + " " + listed.get("fenceReadable"),
                    "the list the edit form loads from carries both");

            var renamed = JsonParser.parseString(getContent(PUT("/api/mcp-servers/" + id, "application/json",
                    "{\"name\":\"workspace-mcp\"}"))).getAsJsonObject();
            assertEquals("true [\"" + file + "\"]", renamed.get("runUnfenced") + " " + renamed.get("fenceReadable"),
                    "a PUT that omits them keeps them");

            assertIsOk(DELETE("/api/mcp-servers/" + id));
            var again = created("{\"name\":\"workspace-mcp\",\"enabled\":false,\"transport\":\"STDIO\",\"command\":\"/bin/true\"}");
            assertEquals("false []", again.get("runUnfenced") + " " + again.get("fenceReadable"),
                    "the settings were the deleted server's, not its name's");

            var cleared = JsonParser.parseString(getContent(PUT("/api/mcp-servers/" + again.get("id").getAsLong(),
                    "application/json", "{\"runUnfenced\":true,\"fenceReadable\":[\"" + file + "\"]}"))).getAsJsonObject();
            assertEquals("true [\"" + file + "\"]", cleared.get("runUnfenced") + " " + cleared.get("fenceReadable"));
            var emptied = JsonParser.parseString(getContent(PUT("/api/mcp-servers/" + again.get("id").getAsLong(),
                    "application/json", "{\"runUnfenced\":false,\"fenceReadable\":[]}"))).getAsJsonObject();
            assertEquals("false []", emptied.get("runUnfenced") + " " + emptied.get("fenceReadable"));
        } finally {
            SkillPromotionService.deleteRecursive(file.getParent());
        }
    }

    @Test
    void theOperatorLetsAServerOpenAppsAndAServerAddedAgainCannot() {
        login();
        var made = created("{\"name\":\"peekaboo\",\"enabled\":false,\"transport\":\"STDIO\",\"command\":\"/bin/true\","
                + "\"mayOpenApps\":true}");
        assertEquals("true false []", made.get("mayOpenApps") + " " + made.get("runUnfenced") + " " + made.get("fenceReadable"),
                "only the switch sent changes");
        var id = made.get("id").getAsLong();
        awaitCommitted(() -> McpServer.<McpServer>findById(id).mayOpenApps, "the column never held it");
        var listed = JsonParser.parseString(getContent(GET("/api/mcp-servers"))).getAsJsonArray().get(0).getAsJsonObject();
        assertEquals("true", listed.get("mayOpenApps").toString(), "the list the edit form loads from carries it");

        var renamed = JsonParser.parseString(getContent(PUT("/api/mcp-servers/" + id, "application/json",
                "{\"name\":\"peekaboo-mcp\"}"))).getAsJsonObject();
        assertEquals("true", renamed.get("mayOpenApps").toString(), "a PUT that omits it keeps it");
        var off = JsonParser.parseString(getContent(PUT("/api/mcp-servers/" + id, "application/json",
                "{\"mayOpenApps\":false}"))).getAsJsonObject();
        assertEquals("false", off.get("mayOpenApps").toString());
        var on = JsonParser.parseString(getContent(PUT("/api/mcp-servers/" + id, "application/json",
                "{\"mayOpenApps\":true}"))).getAsJsonObject();
        assertEquals("true", on.get("mayOpenApps").toString());

        assertIsOk(DELETE("/api/mcp-servers/" + id));
        var again = created("{\"name\":\"peekaboo-mcp\",\"enabled\":false,\"transport\":\"STDIO\",\"command\":\"/bin/true\"}");
        assertEquals("false", again.get("mayOpenApps").toString(), "the switch was the deleted server's, not its name's");
    }

    @Test
    void aReadListTheFenceCannotOpenAndAMistypedSettingAreRefused() {
        login();
        var id = created("{\"name\":\"fenced\",\"enabled\":false,\"transport\":\"STDIO\",\"command\":\"/bin/true\"}")
                .get("id").getAsLong();
        var keyFile = Play.applicationPath.toPath().resolve("certs/.env");
        var cases = new LinkedHashMap<String, String>();
        cases.put("{\"fenceReadable\":[\"tmp/key.json\"]}", "'tmp/key.json' is not an absolute path: give the file's full path.");
        cases.put("{\"fenceReadable\":[\"" + keyFile + "\"]}",
                "'" + keyFile + "' holds the key every stored credential is encrypted under, so no MCP server may read it.");
        cases.put("{\"fenceReadable\":\"" + keyFile + "\"}", "fenceReadable must be a list of file paths");
        cases.put("{\"fenceReadable\":[1]}", "fenceReadable must be a list of file paths");
        cases.put("{\"runUnfenced\":\"yes\"}", "runUnfenced must be true or false");
        cases.put("{\"mayOpenApps\":\"yes\"}", "mayOpenApps must be true or false");
        cases.put("{\"mayOpenApps\":1}", "mayOpenApps must be true or false");
        cases.forEach((body, refused) -> {
            var response = PUT("/api/mcp-servers/" + id, "application/json", body);
            assertEquals(400, response.status.intValue(), body);
            assertEquals(refused, messageOf(response), body);
        });
        var stored = Tx.run(() -> McpServer.<McpServer>findById(id));
        assertEquals("false null false", stored.runUnfenced + " " + stored.fenceReadable + " " + stored.mayOpenApps,
                "nothing refused was stored");
    }

    @Test
    void theFenceSettingsApplyToAStdioServerOnly() throws Exception {
        login();
        var readable = hiddenFile();
        try {
            var refused = "runUnfenced, fenceReadable and mayOpenApps apply to a STDIO server only: JClaw starts no process"
                    + " for an HTTP one.";
            for (var loosening : List.of("\"runUnfenced\":true", "\"fenceReadable\":[\"" + readable + "\"]", "\"mayOpenApps\":true")) {
                var create = POST("/api/mcp-servers", "application/json",
                        "{\"name\":\"remote\",\"enabled\":false,\"transport\":\"HTTP\",\"url\":\"http://127.0.0.1:1/mcp\","
                                + loosening + "}");
                assertEquals(400, create.status.intValue(), loosening);
                assertEquals(refused, messageOf(create), loosening);
                assertNull(Tx.run(() -> McpServer.findByName("remote")), loosening);
            }
        } finally {
            SkillPromotionService.deleteRecursive(readable.getParent());
        }
        var id = createHttpServer("remote", "http://127.0.0.1:1/mcp", false);
        var update = PUT("/api/mcp-servers/" + id, "application/json",
                "{\"runUnfenced\":false,\"fenceReadable\":[],\"mayOpenApps\":false}");
        assertIsOk(update);
    }

    @Test
    void theMainAgentCannotLetAServerOpenAppsNorChangeHowOneThatMayStarts() {
        login();
        var plain = created("{\"name\":\"plain\",\"enabled\":false,\"transport\":\"STDIO\",\"command\":\"/bin/true\"}")
                .get("id").getAsLong();
        var opener = created("{\"name\":\"peekaboo\",\"enabled\":false,\"transport\":\"STDIO\",\"command\":\"/bin/true\","
                + "\"mayOpenApps\":true}").get("id").getAsLong();
        var openerConfig = Tx.run(() -> McpServer.<McpServer>findById(opener).configJson);
        clearCookies();
        var main = new MainCaller(mainAgentId(), AuthFixture.seedBearerToken());
        var switchRefused = "runUnfenced, fenceReadable and mayOpenApps are operator-only: they loosen the fence every"
                + " stdio server starts behind, the same fence the Main Agent's own commands run behind.";

        assertOperatorOnly(switchRefused, main.call(r -> PUT(r, "/api/mcp-servers/" + plain, "application/json",
                "{\"mayOpenApps\":true}")));
        assertOperatorOnly(switchRefused, main.call(r -> PUT(r, "/api/mcp-servers/" + opener, "application/json",
                "{\"mayOpenApps\":false}")));
        assertOperatorOnly(switchRefused, main.call(r -> POST(r, "/api/mcp-servers", "application/json",
                "{\"name\":\"main-opener\",\"enabled\":false,\"transport\":\"STDIO\",\"command\":\"/bin/true\","
                        + "\"mayOpenApps\":true}")));
        var startRefused = "MCP server 'peekaboo' may open apps, so only the operator may change its transport, command,"
                + " arguments or environment: any of them could run code that opens a program outside the fence.";
        for (var change : List.of("{\"command\":\"/bin/cat\"}", "{\"args\":[\"-n\"]}", "{\"env\":{\"EXTRA\":\"1\"}}",
                "{\"transport\":\"HTTP\",\"url\":\"http://127.0.0.1:1/mcp\"}")) {
            assertOperatorOnly(startRefused, main.call(r -> PUT(r, "/api/mcp-servers/" + opener, "application/json", change)));
        }

        // Controls: an unchanged echo is no change, and a server without the switch is main's to change.
        assertIsOk(main.call(r -> PUT(r, "/api/mcp-servers/" + opener, "application/json",
                "{\"mayOpenApps\":true,\"enabled\":false}")));
        assertIsOk(main.call(r -> PUT(r, "/api/mcp-servers/" + plain, "application/json", "{\"command\":\"/bin/cat\"}")));
        awaitCommitted(() -> McpServer.<McpServer>findById(plain).configJson.contains("/bin/cat"),
                "main's change to the plain server never saved");
        assertEquals("false true STDIO " + openerConfig, Tx.run(() -> {
            McpServer stored = McpServer.findById(opener);
            return McpServer.<McpServer>findById(plain).mayOpenApps + " " + stored.mayOpenApps + " " + stored.transport
                    + " " + stored.configJson;
        }), "nothing main was refused was stored");
        assertNull(Tx.run(() -> McpServer.findByName("main-opener")));
    }

    /** A jclaw_api call from the Main Agent, as ApiSystemControllerTest sends one. */
    private final class MainCaller {
        private final long agentId;
        private final String bearer;

        MainCaller(long agentId, String bearer) {
            this.agentId = agentId;
            this.bearer = bearer;
        }

        Http.Response call(Function<Http.Request, Http.Response> send) {
            var request = newRequest();
            request.headers.put("authorization", new Http.Header("authorization", "Bearer " + bearer));
            request.headers.put(RequestPrincipal.AGENT_ID_HEADER,
                    new Http.Header(RequestPrincipal.AGENT_ID_HEADER, String.valueOf(agentId)));
            try {
                return send.apply(request);
            } finally {
                // A bearer call answers with a Set-Cookie carrying the agent principal; the cookie jar is JVM-global.
                clearCookies();
            }
        }
    }

    /** setUp wipes the database, provisioned main included, so main is made here as ApiSystemControllerTest does. */
    private static long mainAgentId() {
        return Tx.run(() -> {
            var found = Agent.findByName(Agent.MAIN_AGENT_NAME);
            return found != null ? found.id
                    : AgentService.create(Agent.MAIN_AGENT_NAME, "openrouter", "gpt-4.1").id;
        });
    }

    private static void assertOperatorOnly(String message, Http.Response response) {
        var body = JsonParser.parseString(getContent(response)).getAsJsonObject();
        var refusal = body.has("code") ? body.get("code").getAsString() + " " + body.get("message").getAsString() : body;
        assertEquals("403 operator_only " + message, response.status + " " + refusal);
    }

    @Test
    void whereTheFenceCannotStartAStdioServerIsNotStartedAndItsErrorSaysWhy() {
        login();
        HarnessSandbox.setCustomAgentOverrideForTest(
                CustomAgentOverride.unavailable("bwrap cannot create namespaces here (test)"));
        var id = created("{\"name\":\"nosandbox\",\"enabled\":true,\"transport\":\"STDIO\",\"command\":\"/bin/cat\"}")
                .get("id").getAsLong();
        var expected = "transport build failed: The fence every STDIO server starts behind cannot start here: bwrap cannot"
                + " create namespaces here (test). JClaw starts this server only behind it, unless the operator switches"
                + " Run without the fence on for it.";
        awaitCommitted(() -> expected.equals(McpConnectionManager.lastError("nosandbox")),
                () -> "lastError: " + McpConnectionManager.lastError("nosandbox"));
        var view = JsonParser.parseString(getContent(GET("/api/mcp-servers/" + id))).getAsJsonObject();
        assertEquals("ERROR " + expected, view.get("status").getAsString() + " " + view.get("lastError").getAsString());
    }

    /**
     * JF-797: on Linux the operator's save, through the API the Settings page uses, takes into a loosened server's
     * record only the npm and uv project files it confirms: one it would add is refused, listing it, until a save names
     * it, and the save then records what is there, dropping a file removed since.
     */
    @Test
    @EnabledOnOs(OS.LINUX)
    void onLinuxTheOperatorsSaveTakesInOnlyTheProjectFilesItConfirms() throws Exception {
        login();
        var project = SandboxHiddenRoots.canonical(Files.createTempDirectory("jf797-project-"));
        try {
            var host = hostFiles(project);
            var pyproject = Files.writeString(project.resolve("pyproject.toml"), "");
            var id = created("{\"name\":\"uv-server\",\"enabled\":false," + uvServer(project) + ",\"mayOpenApps\":true}")
                    .get("id").getAsLong();
            assertRecorded(List.of("no record"), id, project, "a server that does not start takes in nothing unconfirmed");

            var refused = PUT("/api/mcp-servers/" + id, "application/json",
                    "{\"enabled\":true,\"acceptProjectFiles\":" + GSON.toJson(host) + "}");
            assertEquals(409, refused.status.intValue());
            var body = JsonParser.parseString(getContent(refused)).getAsJsonObject();
            assertEquals("conflict", body.get("code").getAsString());
            assertEquals(List.of(pyproject.toString()), paths(body));
            assertEquals("On Linux JClaw starts MCP server 'uv-server' only with the npm and uv project files the operator"
                    + " has confirmed where it starts, and these are new: " + pyproject + ". The Main Agent's commands"
                    + " could have made them. Check them, then confirm to save.", body.get("message").getAsString());
            assertFalse(Tx.run(() -> McpServer.<McpServer>findById(id).enabled), "a refused save changes nothing");

            var confirmed = new ArrayList<>(host);
            confirmed.addAll(paths(body));
            assertIsOk(PUT("/api/mcp-servers/" + id, "application/json",
                    "{\"enabled\":true,\"acceptProjectFiles\":" + GSON.toJson(confirmed) + "}"));
            assertRecorded(List.of(pyproject.toString()), id, project, "the confirmed save");

            var uvLock = Files.writeString(project.resolve("uv.lock"), "");
            var stale = PUT("/api/mcp-servers/" + id, "application/json",
                    "{\"requiresApproval\":true,\"acceptProjectFiles\":[\"" + pyproject + "\"]}");
            assertEquals(409, stale.status.intValue());
            assertEquals(List.of(uvLock.toString()), paths(JsonParser.parseString(getContent(stale)).getAsJsonObject()));

            Files.delete(pyproject);
            assertIsOk(PUT("/api/mcp-servers/" + id, "application/json",
                    "{\"requiresApproval\":true,\"acceptProjectFiles\":[\"" + uvLock + "\"]}"));
            assertRecorded(List.of(uvLock.toString()), id, project, "a confirmed save drops a file removed since");
        } finally {
            SkillPromotionService.deleteRecursive(project);
        }
    }

    /**
     * JF-797: switching a server off is never refused for a project file not yet confirmed, and keeps the record; the
     * Main Agent's save neither refreshes the record nor confirms a file, and a server it adds has none.
     */
    @Test
    @EnabledOnOs(OS.LINUX)
    void onLinuxNeitherSwitchingOffNorTheMainAgentsSaveTakesInAProjectFile() throws Exception {
        login();
        var project = SandboxHiddenRoots.canonical(Files.createTempDirectory("jf797-project-"));
        try {
            var id = created("{\"name\":\"uv-server\",\"enabled\":true," + uvServer(project) + ",\"mayOpenApps\":true,"
                    + "\"acceptProjectFiles\":" + GSON.toJson(hostFiles(project)) + "}").get("id").getAsLong();
            assertRecorded(List.of(), id, project, "nothing there to confirm");
            var pyproject = Files.writeString(project.resolve("pyproject.toml"), "");

            assertIsOk(PUT("/api/mcp-servers/" + id, "application/json", "{\"enabled\":false}"));
            assertRecorded(List.of(), id, project, "switching off keeps the record");

            clearCookies();
            var main = new MainCaller(mainAgentId(), AuthFixture.seedBearerToken());
            assertIsOk(main.call(r -> PUT(r, "/api/mcp-servers/" + id, "application/json",
                    "{\"requiresApproval\":true,\"acceptProjectFiles\":[\"" + pyproject + "\"]}")));
            awaitCommitted(() -> Tx.run(() -> McpServer.<McpServer>findById(id).requiresApproval),
                    "the Main Agent's save never landed");
            assertRecorded(List.of(), id, project, "the Main Agent's save keeps the record");
            var mainMade = JsonParser.parseString(getContent(main.call(r -> POST(r, "/api/mcp-servers", "application/json",
                    "{\"name\":\"main-made\",\"enabled\":false," + uvServer(project) + "}")))).getAsJsonObject()
                    .get("id").getAsLong();
            awaitCommitted(() -> Tx.run(() -> McpServer.<McpServer>findById(mainMade)) != null,
                    "the Main Agent's server never saved");
            assertNull(Tx.run(() -> McpServer.<McpServer>findById(mainMade).savedProjectFiles),
                    "a server the Main Agent adds has no record");
        } finally {
            SkillPromotionService.deleteRecursive(project);
        }
    }

    /**
     * JF-797: on Linux the operator's save of a loosened server whose start looks for no npm or uv project file asks
     * nothing and records an empty set, the record such a server's start never refuses against.
     */
    @Test
    @EnabledOnOs(OS.LINUX)
    void onLinuxASaveOfALoosenedServerWhoseStartLooksForNoProjectFileAsksNothingAndRecordsAnEmptySet() throws Exception {
        login();
        var tree = SandboxHiddenRoots.canonical(Files.createTempDirectory("jf797-plain-"));
        try {
            var script = Files.writeString(tree.resolve("server.sh"), "#!/bin/sh\n");
            Files.setPosixFilePermissions(script,
                    PosixFilePermissions.fromString("rwxr-xr-x"));
            var id = created("{\"name\":\"plain\",\"enabled\":true,\"transport\":\"STDIO\",\"command\":\"" + script
                    + "\",\"runUnfenced\":true}").get("id").getAsLong();
            assertEquals("{}", Tx.run(() -> McpServer.<McpServer>findById(id).savedProjectFiles));
        } finally {
            SkillPromotionService.deleteRecursive(tree);
        }
    }

    /**
     * JF-797: on Linux a recorded project file deleted and made again since the operator's save is not the one the save
     * recorded, so the next save lists it to confirm like a new file, and changes nothing until a save confirms it;
     * after that a save asks nothing. One only written to is still the one recorded, and asks nothing.
     */
    @Test
    @EnabledOnOs(OS.LINUX)
    void onLinuxAProjectFileMadeAgainSinceTheSaveIsConfirmedLikeANewOne() throws Exception {
        login();
        var project = SandboxHiddenRoots.canonical(Files.createTempDirectory("jf797-project-"));
        try {
            var confirmed = new ArrayList<>(hostFiles(project));
            var pyproject = Files.writeString(project.resolve("pyproject.toml"), "");
            confirmed.add(pyproject.toString());
            var id = created("{\"name\":\"uv-server\",\"enabled\":true," + uvServer(project) + ",\"mayOpenApps\":true,"
                    + "\"acceptProjectFiles\":" + GSON.toJson(confirmed) + "}").get("id").getAsLong();
            assertRecorded(List.of(pyproject.toString()), id, project, "the confirmed create");
            Files.writeString(pyproject, "[project]\n", StandardOpenOption.APPEND);
            assertIsOk(PUT("/api/mcp-servers/" + id, "application/json", "{\"requiresApproval\":true}"));

            Files.delete(pyproject);
            Files.writeString(pyproject, "");
            var refused = PUT("/api/mcp-servers/" + id, "application/json", "{\"requiresApproval\":false}");
            assertEquals(409, refused.status.intValue());
            var body = JsonParser.parseString(getContent(refused)).getAsJsonObject();
            assertEquals(List.of(pyproject.toString()), paths(body));
            assertEquals("On Linux JClaw starts MCP server 'uv-server' only with the npm and uv project files the operator"
                    + " has confirmed where it starts, and these are new: " + pyproject + ". The Main Agent's commands"
                    + " could have made them. Check them, then confirm to save.", body.get("message").getAsString());
            assertTrue(Tx.run(() -> McpServer.<McpServer>findById(id).requiresApproval), "a refused save changes nothing");

            assertIsOk(PUT("/api/mcp-servers/" + id, "application/json",
                    "{\"requiresApproval\":false,\"acceptProjectFiles\":[\"" + pyproject + "\"]}"));
            assertIsOk(PUT("/api/mcp-servers/" + id, "application/json", "{\"requiresApproval\":true}"));
        } finally {
            SkillPromotionService.deleteRecursive(project);
        }
    }

    /** JF-797: a save whose acceptProjectFiles is not a list of paths is refused and changes nothing. */
    @Test
    void aSaveWhoseAcceptedProjectFilesAreNotAListOfPathsIsRefused() {
        login();
        var id = created("{\"name\":\"uv-server\",\"enabled\":false,\"transport\":\"STDIO\",\"command\":\"uvx\"}")
                .get("id").getAsLong();
        for (var accepted : List.of("\"/srv/p/pyproject.toml\"", "[\"/srv/p/pyproject.toml\",3]", "[[]]")) {
            var refused = PUT("/api/mcp-servers/" + id, "application/json",
                    "{\"enabled\":true,\"acceptProjectFiles\":" + accepted + "}");
            assertEquals(400, refused.status.intValue(), accepted);
            assertEquals("acceptProjectFiles must be a list of paths", messageOf(refused), accepted);
        }
        assertFalse(Tx.run(() -> McpServer.<McpServer>findById(id).enabled));
        assertIsOk(PUT("/api/mcp-servers/" + id, "application/json", "{\"enabled\":true,\"acceptProjectFiles\":[]}"));
    }

    private static final String COMMAND_LINE_REFUSAL = "400 invalid_request MCP server '%s' cannot run without the fence,"
            + " read files in JClaw's own folders or open apps while its command is a shell given a command line, as with"
            + " -c: JClaw keeps what such a server starts from changing, and cannot tell what that line starts. Make the"
            + " server's command the program the line runs, with its arguments.";

    private static final String UV_PYTHON_REFUSAL = "400 invalid_request MCP server '%s' cannot run without the fence,"
            + " read files in JClaw's own folders or open apps while uv picks the Python it runs: JClaw keeps what such a"
            + " server starts from changing, and cannot tell which Python uv will find. Name the Python interpreter by its"
            + " full path with --python, before the program uv runs.";

    private static final String UV_OPTION_REFUSAL = "400 invalid_request MCP server '%s' cannot run without the fence,"
            + " read files in JClaw's own folders or open apps while uv takes an option JClaw does not know, %s: JClaw"
            + " keeps what such a server starts from changing, and cannot tell which Python uv will run. Name the Python"
            + " interpreter by its full path with --python, ahead of that option.";

    /**
     * JF-799: the operator ruled that a uv run is loosened only where an absolute path names its Python, with --python or
     * in UV_PYTHON, and that the refusal says to name it so. A version, no request and a relative path are refused, on a
     * new server and on one a save would loosen, and the save changes nothing; so is an option of uv's JClaw does not
     * know, ahead of the request. An absolute --python and an absolute UV_PYTHON save.
     */
    @Test
    void aSaveThatWouldLoosenAUvRunWithoutAnAbsolutePythonIsRefused() {
        login();
        for (var args : List.of("[\"mcp-server-fetch\"]", "[\"--python\",\"3.13\",\"mcp-server-fetch\"]",
                "[\"-p\",\"bin/python3\",\"mcp-server-fetch\"]")) {
            assertRefused(UV_PYTHON_REFUSAL.formatted("uvx-pick"), POST("/api/mcp-servers", "application/json",
                    "{\"name\":\"uvx-pick\",\"enabled\":false,\"transport\":\"STDIO\",\"command\":\"uvx\",\"args\":" + args
                            + ",\"mayOpenApps\":true}"));
        }
        assertNull(Tx.run(() -> McpServer.findByName("uvx-pick")), "a refused save adds nothing");

        var fenced = created("{\"name\":\"uv-run\",\"enabled\":false,\"transport\":\"STDIO\",\"command\":\"uv\","
                + "\"args\":[\"run\",\"server.py\"]}").get("id").getAsLong();
        assertRefused(UV_PYTHON_REFUSAL.formatted("uv-run"), PUT("/api/mcp-servers/" + fenced, "application/json",
                "{\"runUnfenced\":true}"));
        assertFalse(Tx.run(() -> McpServer.<McpServer>findById(fenced).runUnfenced), "a refused save changes nothing");

        assertRefused(UV_OPTION_REFUSAL.formatted("uvx-option", "--jf799-flag"), POST("/api/mcp-servers",
                "application/json", "{\"name\":\"uvx-option\",\"enabled\":false,\"transport\":\"STDIO\",\"command\":"
                        + "\"uvx\",\"args\":[\"--jf799-flag\",\"-p\",\"/usr/bin/python3\",\"tool\"],\"mayOpenApps\":true}"));

        created("{\"name\":\"uvx-path\",\"enabled\":false,\"transport\":\"STDIO\",\"command\":\"uvx\","
                + "\"args\":[\"--python\",\"/usr/bin/python3\",\"mcp-server-fetch\"],\"mayOpenApps\":true}");
        created("{\"name\":\"uvx-env\",\"enabled\":false,\"transport\":\"STDIO\",\"command\":\"uvx\","
                + "\"args\":[\"mcp-server-fetch\"],\"env\":{\"UV_PYTHON\":\"/usr/bin/python3\"},\"mayOpenApps\":true}");
        assertEquals(List.of(true, true), Tx.run(() -> List.of(McpServer.findByName("uvx-path").mayOpenApps,
                McpServer.findByName("uvx-env").mayOpenApps)));
    }

    /**
     * JF-799: the operator ruled that a server whose command is a shell given a command line is not loosened. A save
     * that would loosen one, or make a loosened server's command such a shell, is refused and changes nothing; such a
     * server that is not loosened, and a loosened shell that runs a script, save as before.
     */
    @Test
    void aSaveThatWouldLoosenAShellGivenACommandLineIsRefused() {
        login();
        assertRefused(COMMAND_LINE_REFUSAL.formatted("sh-line"), POST("/api/mcp-servers", "application/json",
                "{\"name\":\"sh-line\",\"enabled\":false,\"transport\":\"STDIO\",\"command\":\"sh\","
                        + "\"args\":[\"-c\",\"node /srv/x.js\"],\"mayOpenApps\":true}"));
        assertNull(Tx.run(() -> McpServer.findByName("sh-line")), "a refused save adds nothing");

        var line = created("{\"name\":\"bash-line\",\"enabled\":false,\"transport\":\"STDIO\",\"command\":\"/bin/bash\","
                + "\"args\":[\"-lc\",\"node /srv/x.js\"]}").get("id").getAsLong();
        assertRefused(COMMAND_LINE_REFUSAL.formatted("bash-line"), PUT("/api/mcp-servers/" + line, "application/json",
                "{\"runUnfenced\":true}"));
        assertFalse(Tx.run(() -> McpServer.<McpServer>findById(line).runUnfenced), "a refused save changes nothing");

        var script = created("{\"name\":\"sh-script\",\"enabled\":false,\"transport\":\"STDIO\",\"command\":\"sh\","
                + "\"args\":[\"/srv/x.sh\"],\"mayOpenApps\":true}").get("id").getAsLong();
        assertRefused(COMMAND_LINE_REFUSAL.formatted("sh-script"), PUT("/api/mcp-servers/" + script, "application/json",
                "{\"command\":\"/usr/bin/env\",\"args\":[\"bash\",\"-c\",\"node /srv/x.js\"]}"));
        assertEquals(List.of("/srv/x.sh"), Tx.run(() -> {
            McpServer row = McpServer.findById(script);
            return McpServerService.explodeConfigJson(row.transport, row.configJson).args();
        }), "a refused save changes nothing");
    }

    private static final String ENV_LINE_REFUSAL = "400 invalid_request MCP server '%s' cannot run without the fence, read"
            + " files in JClaw's own folders or open apps while JClaw cannot tell which program the #! line of %s has env"
            + " start: JClaw keeps what such a server starts from changing. Make the server's command that program, with"
            + " the script as its first argument, or write the words after env's -S plainly, with no ${NAME}.";

    /**
     * JF-859: a server that starts through a script whose env {@code -S} string JClaw cannot split exactly is not
     * loosened, as one whose own env command line is not: a save that would loosen it, or point a loosened server at
     * such a script, is refused naming the script, and changes nothing. The script may be the interpreter another names.
     * Not loosened, such a server saves, and so does a loosened one whose string is plain.
     */
    @Test
    void aSaveThatWouldLoosenAServerWhoseScriptsEnvLineCannotBeReadIsRefused() throws Exception {
        login();
        var tree = SandboxHiddenRoots.canonical(Files.createTempDirectory("jf859-"));
        try {
            var plain = script(tree.resolve("plain"), "#!/usr/bin/env -S sh -u");
            var variable = script(tree.resolve("variable"), "#!/usr/bin/env -S PATH=/opt/jf859:${PATH} sh");
            var through = script(tree.resolve("through"), "#!" + variable);
            var gnus = script(tree.resolve("gnus"), "#!/usr/bin/gnuenv -S ${TOOL} x");

            for (var server : List.of(variable, through, gnus)) {
                var unread = server.equals(through) ? variable : server;
                assertRefused(ENV_LINE_REFUSAL.formatted("env-line", unread), POST("/api/mcp-servers", "application/json",
                        "{\"name\":\"env-line\",\"enabled\":false,\"transport\":\"STDIO\",\"command\":\"" + server
                                + "\",\"mayOpenApps\":true}"));
            }
            assertNull(Tx.run(() -> McpServer.findByName("env-line")), "a refused save adds nothing");

            var fenced = created("{\"name\":\"env-fenced\",\"enabled\":false,\"transport\":\"STDIO\",\"command\":\""
                    + variable + "\"}").get("id").getAsLong();
            assertRefused(ENV_LINE_REFUSAL.formatted("env-fenced", variable), PUT("/api/mcp-servers/" + fenced,
                    "application/json", "{\"runUnfenced\":true}"));
            assertFalse(Tx.run(() -> McpServer.<McpServer>findById(fenced).runUnfenced), "a refused save changes nothing");

            var loose = created("{\"name\":\"env-plain\",\"enabled\":false,\"transport\":\"STDIO\",\"command\":\""
                    + plain + "\",\"mayOpenApps\":true}").get("id").getAsLong();
            assertRefused(ENV_LINE_REFUSAL.formatted("env-plain", variable), PUT("/api/mcp-servers/" + loose,
                    "application/json", "{\"command\":\"" + variable + "\"}"));
            assertEquals(plain.toString(), Tx.run(() -> {
                McpServer row = McpServer.findById(loose);
                return McpServerService.explodeConfigJson(row.transport, row.configJson).command();
            }), "a refused save changes nothing");
        } finally {
            SkillPromotionService.deleteRecursive(tree);
        }
    }

    private static final String SHELL_LINE_REFUSAL = "400 invalid_request MCP server '%s' cannot run without the fence,"
            + " read files in JClaw's own folders or open apps while the #! line of %s gives a shell a command line, as with"
            + " -c: JClaw keeps what such a server starts from changing, and cannot tell what that line starts. Write the #!"
            + " line to name the program that command line starts, or make that program the server's command, with its"
            + " arguments.";

    private static final String UV_LINE_REFUSAL = "400 invalid_request MCP server '%s' cannot run without the fence, read"
            + " files in JClaw's own folders or open apps while uv picks the Python the #! line of %s has it run: JClaw"
            + " keeps what such a server starts from changing, and cannot tell which Python uv will find. Name the Python"
            + " interpreter by its full path with --python on that line, as in uv run --python /full/path/to/python3"
            + " --script.";

    private static final String UV_LINE_OPTION_REFUSAL = "400 invalid_request MCP server '%s' cannot run without the fence,"
            + " read files in JClaw's own folders or open apps while the #! line of %s gives uv an option JClaw does not"
            + " know, %s: JClaw keeps what such a server starts from changing, and cannot tell which Python uv will run."
            + " Name the Python interpreter by its full path with --python on that line, ahead of that option.";

    /**
     * JF-859: a server that starts through a script whose {@code #!} line gives a shell a command line, or has uv run
     * the script with a Python it picks, is not loosened, as one whose own command does so is not: a save that would
     * loosen it, or point a loosened server at such a script, is refused naming the script, and changes nothing. A line
     * that names uv's Python by its full path saves, and so does one whose interpreter runs the script itself.
     */
    @Test
    void aSaveThatWouldLoosenAServerWhoseScriptsLineRunsWhatJclawCannotTellIsRefused() throws Exception {
        login();
        var tree = SandboxHiddenRoots.canonical(Files.createTempDirectory("jf859-"));
        try {
            var refusals = new LinkedHashMap<Path, String>();
            for (var line : List.of("/bin/sh -c", "/usr/bin/env -S bash -c \"node /srv/x.js\"",
                    "/usr/bin/gnuenv -S bash -c x")) {
                var file = script(tree.resolve("shell" + refusals.size()), "#!" + line);
                refusals.put(file, SHELL_LINE_REFUSAL.formatted("line", file));
            }
            for (var line : List.of("/usr/bin/env -S uv run --script", "/usr/bin/env -S uvx --python 3.13 tool",
                    "/usr/bin/gnuenv -S uv run --script")) {
                var file = script(tree.resolve("uv" + refusals.size()), "#!" + line);
                refusals.put(file, UV_LINE_REFUSAL.formatted("line", file));
            }
            var option = script(tree.resolve("option"), "#!/usr/bin/env -S uv run --jf859-flag --script");
            refusals.put(option, UV_LINE_OPTION_REFUSAL.formatted("line", option, "--jf859-flag"));

            for (var refusal : refusals.entrySet()) {
                assertRefused(refusal.getValue(), POST("/api/mcp-servers", "application/json", lineServer("line",
                        refusal.getKey(), true)));
            }
            assertNull(Tx.run(() -> McpServer.findByName("line")), "a refused save adds nothing");

            var fenced = created(lineServer("line", option, false)).get("id").getAsLong();
            assertRefused(UV_LINE_OPTION_REFUSAL.formatted("line", option, "--jf859-flag"), PUT("/api/mcp-servers/" + fenced,
                    "application/json", "{\"runUnfenced\":true}"));
            assertFalse(Tx.run(() -> McpServer.<McpServer>findById(fenced).runUnfenced), "a refused save changes nothing");

            var saved = List.of("/bin/sh -e", "/usr/bin/env sh", "/usr/bin/env -S sh -u",
                    "/usr/bin/env -S uv run --python /usr/bin/python3 --script");
            for (var line : saved) {
                var name = "line" + saved.indexOf(line);
                created(lineServer(name, script(tree.resolve(name), "#!" + line), true));
                assertTrue(Tx.run(() -> McpServer.findByName(name).mayOpenApps), line);
            }
        } finally {
            SkillPromotionService.deleteRecursive(tree);
        }
    }

    private static String lineServer(String name, Path script, boolean mayOpenApps) {
        return "{\"name\":\"" + name + "\",\"enabled\":false,\"transport\":\"STDIO\",\"command\":\"" + script
                + "\",\"mayOpenApps\":" + mayOpenApps + "}";
    }

    private static Path script(Path file, String shebang) throws IOException {
        Files.writeString(file, shebang + "\n");
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rwxr-xr-x"));
        return file;
    }

    /**
     * JF-799: the operator ruled that a save loosening a server is refused while a process the Main Agent's commands
     * left running is there, naming each, since it started behind a fence that did not lock what the save does: turning
     * on a loosening, and changing how a loosened server starts. A save that loosens nothing goes through meanwhile, and
     * once the process is stopped so does the refused one.
     */
    @Test
    void aSaveThatLoosensAServerIsRefusedWhileTheMainAgentsCommandLeftAProcessRunning() throws Exception {
        login();
        mainAgentId();
        var allowlist = Tx.run(() -> ConfigService.get("shell.allowlist"));
        Tx.run(() -> ConfigService.set("shell.allowlist", "sleep,echo"));
        var plain = created("{\"name\":\"plain\",\"enabled\":false,\"transport\":\"STDIO\",\"command\":\"/bin/true\"}")
                .get("id").getAsLong();
        var loose = created("{\"name\":\"loose\",\"enabled\":false,\"transport\":\"STDIO\",\"command\":\"/bin/true\","
                + "\"mayOpenApps\":true}").get("id").getAsLong();
        var file = hiddenFile();
        var sleeper = startedByTheMainAgent("sleep 4797 & echo started", "4797");
        try {
            var refusal = runningRefusal("pid " + sleeper.pid() + " (" + sleeper.info().commandLine().orElseThrow() + ")");

            assertRefused(refusal.formatted("added"), POST("/api/mcp-servers", "application/json",
                    "{\"name\":\"added\",\"enabled\":false,\"transport\":\"STDIO\",\"command\":\"/bin/true\","
                            + "\"runUnfenced\":true}"));
            assertRefused(refusal.formatted("plain"), PUT("/api/mcp-servers/" + plain, "application/json",
                    "{\"mayOpenApps\":true}"));
            for (var loosening : List.of("{\"args\":[\"--changed\"]}", "{\"runUnfenced\":true}",
                    "{\"fenceReadable\":[\"" + file + "\"]}")) {
                assertRefused(refusal.formatted("loose"), PUT("/api/mcp-servers/" + loose, "application/json", loosening));
            }
            assertEquals("false false [] []", Tx.run(() -> {
                McpServer row = McpServer.findById(plain);
                McpServer loosened = McpServer.findById(loose);
                return row.mayOpenApps + " " + loosened.runUnfenced + " " + loosened.fenceReadableFiles() + " "
                        + McpServerService.explodeConfigJson(loosened.transport, loosened.configJson).args();
            }), "a refused save changes nothing");

            assertIsOk(PUT("/api/mcp-servers/" + loose, "application/json",
                    "{\"command\":\"/bin/true\",\"mayOpenApps\":true,\"requiresApproval\":true}"));
            assertIsOk(PUT("/api/mcp-servers/" + plain, "application/json", "{\"args\":[\"--changed\"]}"));
        } finally {
            stopTheMainAgents(sleeper);
            SkillPromotionService.deleteRecursive(file.getParent());
            restoreAllowlist(allowlist);
        }
        assertIsOk(PUT("/api/mcp-servers/" + plain, "application/json", "{\"mayOpenApps\":true}"));
    }

    /**
     * JF-791: a custom agent's commands take the program lock too, so a process one left running started without what
     * a later save locks, as one the Main Agent's commands left did. The save that loosens a server is refused, naming
     * each process with the agent whose commands left it, the Main Agent's first and the rest by name, whichever
     * started or was made first, and goes through once they are stopped.
     */
    @Test
    void aSaveThatLoosensAServerIsRefusedWhileACustomAgentsCommandLeftAProcessRunning() throws Exception {
        login();
        mainAgentId();
        var helper = "jf791-helper";
        var auditor = "jf791-auditor";
        Tx.run(() -> AgentService.create(helper, "openrouter", "gpt-4.1"));
        Tx.run(() -> AgentService.create(auditor, "openrouter", "gpt-4.1"));
        var allowlist = Tx.run(() -> ConfigService.get("shell.allowlist"));
        Tx.run(() -> ConfigService.set("shell.allowlist", "sleep,echo"));
        var added = "{\"name\":\"added\",\"enabled\":false,\"transport\":\"STDIO\",\"command\":\"/bin/true\","
                + "\"runUnfenced\":true}";
        var helpers = startedBy(helper, "sleep 4791 & echo started", "4791");
        ProcessHandle mains = null;
        ProcessHandle auditors = null;
        try {
            assertRefused("409 conflict MCP server 'added' is not saved: the commands of agent 'jf791-helper' left "
                    + label(helpers) + " running, which started behind a sandbox that does not keep what this save"
                    + " would let the server start from changing, so it could still change it. Stop it under Running in the"
                    + " background in Settings > Shell Execution, then save again.",
                    POST("/api/mcp-servers", "application/json", added));

            mains = startedByTheMainAgent("sleep 4792 & echo started", "4792");
            assertRefused("409 conflict MCP server 'added' is not saved: the Main Agent's commands left " + label(mains)
                    + " running and the commands of agent 'jf791-helper' left " + label(helpers) + " running, which"
                    + " started behind a sandbox that does not keep what this save would let the server start from"
                    + " changing, so they could still change it. Stop them under Running in the background in Settings"
                    + " > Shell Execution, then save again.", POST("/api/mcp-servers", "application/json", added));

            auditors = startedBy(auditor, "sleep 4793 & echo started", "4793");
            assertRefused("409 conflict MCP server 'added' is not saved: the Main Agent's commands left " + label(mains)
                    + " running, the commands of agent 'jf791-auditor' left " + label(auditors) + " running and the"
                    + " commands of agent 'jf791-helper' left " + label(helpers) + " running, which started behind a"
                    + " sandbox that does not keep what this save would let the server start from changing, so they"
                    + " could still change it. Stop them under Running in the background in Settings > Shell"
                    + " Execution, then save again.", POST("/api/mcp-servers", "application/json", added));
            assertNull(Tx.run(() -> McpServer.findByName("added")), "a refused save adds nothing");
        } finally {
            stopTheMainAgents(helpers);
            if (mains != null) stopTheMainAgents(mains);
            if (auditors != null) stopTheMainAgents(auditors);
            restoreAllowlist(allowlist);
            SkillPromotionService.deleteRecursive(AgentService.workspacePath(helper));
            SkillPromotionService.deleteRecursive(AgentService.workspacePath(auditor));
        }
        created(added);
    }

    /** {@code process} as a refusal names it: its pid and its command line. */
    private static String label(ProcessHandle process) {
        return "pid " + process.pid() + " (" + process.info().commandLine().orElseThrow() + ")";
    }

    /**
     * JF-799: where lsof cannot say what agents' commands left running, failing to start or outlasting its 10 s,
     * a save that loosens a server is refused, since a process it missed would still hold the old lock. On Linux the
     * listing reads /proc, which always answers.
     */
    @Test
    void aSaveThatLoosensAServerIsRefusedWhileWhatIsRunningCannotBeListed() throws Exception {
        assumeTrue(!System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("linux"),
                "Linux lists from /proc");
        login();
        mainAgentId();
        var allowlist = Tx.run(() -> ConfigService.get("shell.allowlist"));
        Tx.run(() -> ConfigService.set("shell.allowlist", "sleep,echo"));
        var slowLsof = Files.createTempFile("jf799-lsof", ".sh");
        Files.writeString(slowLsof, "#!/bin/sh\nexec sleep 30\n");
        Files.setPosixFilePermissions(slowLsof, PosixFilePermissions.fromString("rwx------"));
        var sleeper = startedByTheMainAgent("sleep 4799 & echo started", "4799");
        try {
            var unlisted = "MCP server 'x' is not saved: JClaw could not list the programs agents' commands left running,"
                    + " and one that started behind a sandbox that does not keep what this save would let the server"
                    + " start from changing could still change it. Save again in a moment.";
            for (var lsof : List.of(Path.of("/nonexistent-jf799/lsof"), slowLsof)) {
                assertEquals(unlisted, BackgroundProcesses.callWithLsofForTest(lsof, LSOF_TIMEOUT,
                        () -> Tx.run(() -> McpServerFence.runningProcessesRefusal("x"))), lsof.toString());
            }
            var named = runningRefusal("pid " + sleeper.pid() + " (" + sleeper.info().commandLine().orElseThrow() + ")");
            assertEquals(named.substring("409 conflict ".length()).formatted("x"),
                    Tx.run(() -> McpServerFence.runningProcessesRefusal("x")));
        } finally {
            stopTheMainAgents(sleeper);
            Files.deleteIfExists(slowLsof);
            restoreAllowlist(allowlist);
        }
    }

    /**
     * JF-799: a tmux server the Main Agent's command started keeps running after the command, behind the fence it started
     * with, and is named in the refusal of a save that loosens a server; the session's own program is the server's.
     */
    @Test
    void aTmuxServerTheMainAgentsCommandStartedRefusesASaveThatLoosensAServer() throws Exception {
        assumeTrue(Files.isExecutable(Path.of("/usr/bin/tmux")) || Files.isExecutable(Path.of("/opt/homebrew/bin/tmux")),
                "no tmux here");
        login();
        mainAgentId();
        var allowlist = Tx.run(() -> ConfigService.get("shell.allowlist"));
        Tx.run(() -> ConfigService.set("shell.allowlist", "tmux"));
        try {
            var pane = startedByTheMainAgent("tmux -L jf799 new-session -d 'sleep 4798'", "4798");
            var server = pane.parent().orElseThrow();
            if (!"tmux".equals(Path.of(server.info().command().orElse("?")).getFileName().toString())) {
                stopTheMainAgents(pane);
                throw new AssertionError("the session's program runs under the tmux server, not " + server.info());
            }
            try {
                var info = server.info();
                assertRefused(runningRefusal("pid " + server.pid() + " ("
                        + info.commandLine().or(info::command).orElseThrow() + ")").formatted("added"),
                        POST("/api/mcp-servers", "application/json", "{\"name\":\"added\",\"enabled\":false,"
                                + "\"transport\":\"STDIO\",\"command\":\"/bin/true\",\"mayOpenApps\":true}"));
            } finally {
                stopTheMainAgents(server);
            }
        } finally {
            restoreAllowlist(allowlist);
        }
        created("{\"name\":\"added\",\"enabled\":false,\"transport\":\"STDIO\",\"command\":\"/bin/true\","
                + "\"mayOpenApps\":true}");
    }

    private static String runningRefusal(String processes) {
        return "409 conflict MCP server '%s' is not saved: the Main Agent's commands left " + processes + " running,"
                + " which started behind a sandbox that does not keep what this save would let the server start from"
                + " changing, so it could still change it. Stop it under Running in the background in Settings > Shell"
                + " Execution, then save again.";
    }

    /** Puts {@code shell.allowlist} back as a test found it, a process-global the next class in the JVM reads. */
    private static void restoreAllowlist(@Nullable String previous) {
        Tx.run(() -> {
            if (previous == null) ConfigService.delete("shell.allowlist");
            else ConfigService.set("shell.allowlist", previous);
        });
    }

    /** A fixture's background process holds fd 3 until it is stopped, so any grace counts it as left running (JF-1386). */
    private static final Duration FIXTURE_GRACE = Duration.ofMillis(50);
    /** The stand-in lsof never answers, so the test needs only its cut-off, not lsof's 10 s (JF-1386). */
    private static final Duration LSOF_TIMEOUT = Duration.ofMillis(300);

    /** The {@code sleep} given {@code seconds} alone, once {@code command}, run as the Main Agent's, started it. */
    private static ProcessHandle startedByTheMainAgent(String command, String seconds) {
        return startedBy(Agent.MAIN_AGENT_NAME, command, seconds);
    }

    /** The {@code sleep} given {@code seconds} alone, once {@code command}, run as agent {@code agent}'s, started it. */
    private static ProcessHandle startedBy(String agent, String command, String seconds) {
        var args = new JsonObject();
        args.addProperty("command", command);
        ShellExecTool.callWithSentinelGraceForTest(FIXTURE_GRACE, () -> Tx.run(() -> ToolContext.withScope(null, null,
                () -> new ShellExecTool().execute(args.toString(), Agent.findByName(agent)))));
        return AwaitFixture.await().alias(command + " starting sleep " + seconds).atMost(Duration.ofSeconds(10))
                .until(() -> ProcessHandle.allProcesses()
                        .filter(h -> h.info().command().filter(c -> c.endsWith("/sleep")).isPresent()
                                && h.info().arguments().filter(a -> List.of(a).equals(List.of(seconds))).isPresent())
                        .findFirst(), Optional::isPresent)
                .orElseThrow();
    }

    /** Stops {@code process} and what it started, as the operator's Stop does, then waits for it to be gone. */
    private static void stopTheMainAgents(ProcessHandle process) {
        BackgroundProcesses.terminate(process);
        AwaitFixture.await().alias("pid " + process.pid() + " stopping").atMost(Duration.ofSeconds(10)).until(() -> !process.isAlive());
    }

    /** {@code response} as {@code "<status> <code> <message>"}, or its status and body where it carries no refusal. */
    private static void assertRefused(String expected, Http.Response response) {
        var body = JsonParser.parseString(getContent(response)).getAsJsonObject();
        assertEquals(expected, response.status + " " + (body.has("code")
                ? body.get("code").getAsString() + " " + body.get("message").getAsString() : body.toString()));
    }

    /** JF-797: on macOS, where Seatbelt holds every project file, no save records one or asks to confirm one. */
    @Test
    @EnabledOnOs(OS.MAC)
    void onMacNoSaveRecordsAProjectFileOrAsksToConfirmOne() throws Exception {
        login();
        var project = SandboxHiddenRoots.canonical(Files.createTempDirectory("jf797-project-"));
        try {
            Files.writeString(project.resolve("pyproject.toml"), "");
            var id = created("{\"name\":\"uv-server\",\"enabled\":false," + uvServer(project) + ",\"mayOpenApps\":true}")
                    .get("id").getAsLong();
            assertIsOk(PUT("/api/mcp-servers/" + id, "application/json", "{\"enabled\":true}"));
            assertNull(Tx.run(() -> McpServer.<McpServer>findById(id).savedProjectFiles));
        } finally {
            SkillPromotionService.deleteRecursive(project);
        }
    }

    private static final Gson GSON = new Gson();

    /**
     * The project files the host itself holds where {@link #uvServer} starts in {@code project}, in the folders above
     * JClaw's own, read before the test makes any there: each test's first save confirms them with its own.
     */
    private static List<String> hostFiles(Path project) {
        var row = new McpServer();
        row.name = "host-files";
        row.transport = McpServer.Transport.STDIO;
        row.configJson = "{\"command\":\"uvx\",\"args\":[\"--python\",\"/usr/bin/python3\",\"--directory\",\""
                + project + "\",\"a-mcp\"]}";
        row.mayOpenApps = true;
        var record = LoosenedServerPrograms.recordFor(row);
        return record == null ? List.of() : List.copyOf(JsonParser.parseString(record).getAsJsonObject().keySet());
    }

    private static String uvServer(Path project) {
        return "\"transport\":\"STDIO\",\"command\":\"uvx\",\"args\":[\"--python\",\"/usr/bin/python3\","
                + "\"--directory\",\"" + project + "\",\"a-mcp\"]";
    }

    private static List<String> paths(JsonObject body) {
        var paths = new ArrayList<String>();
        body.getAsJsonArray("paths").forEach(p -> paths.add(p.getAsString()));
        return paths;
    }

    /**
     * JF-797: on Linux a loosened server's refused start reaches the operator as its connection error, like any start
     * the fence refuses: one through a link the Main Agent's commands could replace, and one where a project file has
     * appeared since the operator's save, which the Main Agent switching the server on does not record.
     */
    @Test
    @EnabledOnOs(OS.LINUX)
    void onLinuxALoosenedServersRefusedStartIsItsConnectionError() throws Exception {
        login();
        var tree = SandboxHiddenRoots.canonical(Files.createTempDirectory("jf797-api-"));
        try {
            var real = Files.createDirectories(tree.resolve("real")).resolve("server");
            Files.writeString(real, "#!/bin/sh\n");
            Files.setPosixFilePermissions(real, PosixFilePermissions.fromString("rwxr-xr-x"));
            var link = Files.createSymbolicLink(
                    Files.createDirectories(tree.resolve("bin")).resolve("server"), real);
            created("{\"name\":\"linked\",\"enabled\":true,\"transport\":\"STDIO\",\"command\":\"" + link
                    + "\",\"runUnfenced\":true}");
            var linkRefused = "transport build failed: MCP server 'linked' is not started: what it starts goes through a"
                    + " link the Main Agent's commands could replace, and on Linux the fence cannot hold a link in place: "
                    + link + " leads to " + real + ". Name the real path in the server's command, arguments or"
                    + " environment, or on the #! line of a script it starts through, instead, or put what the link leads"
                    + " to in place of the link.";
            awaitCommitted(() -> linkRefused.equals(McpConnectionManager.lastError("linked")),
                    () -> "lastError: " + McpConnectionManager.lastError("linked"));

            var project = Files.createDirectories(tree.resolve("project"));
            var id = created("{\"name\":\"uv-server\",\"enabled\":false,\"transport\":\"STDIO\",\"command\":\"uvx\","
                    + "\"args\":[\"--python\",\"/usr/bin/python3\",\"--directory\",\"" + project + "\",\"a-mcp\"],"
                    + "\"runUnfenced\":true,"
                    + "\"acceptProjectFiles\":" + GSON.toJson(hostFiles(project)) + "}").get("id").getAsLong();
            var pyproject = Files.writeString(project.resolve("pyproject.toml"), "");
            clearCookies();
            var main = new MainCaller(mainAgentId(), AuthFixture.seedBearerToken());
            assertIsOk(main.call(r -> PUT(r, "/api/mcp-servers/" + id, "application/json", "{\"enabled\":true}")));
            var appeared = "transport build failed: MCP server 'uv-server' is not started: " + pyproject + " was made where"
                    + " it starts after the operator last saved it, which on Linux the Main Agent's commands could have"
                    + " done. Check it, then save the server again.";
            awaitCommitted(() -> appeared.equals(McpConnectionManager.lastError("uv-server")),
                    () -> "lastError: " + McpConnectionManager.lastError("uv-server"));
            awaitCommitted(() -> Tx.run(() -> appeared.equals(McpServer.<McpServer>findById(id).lastError)),
                    "the server's row never held the error the Settings page shows");
        } finally {
            SkillPromotionService.deleteRecursive(tree);
        }
    }

    /** The paths under {@code folder} the server's record holds, once a fresh Tx sees them as {@code expected}. */
    private static void assertRecorded(List<String> expected, long id, Path folder, String message) {
        awaitCommitted(() -> expected.equals(recordedUnder(id, folder)),
                () -> message + ": " + recordedUnder(id, folder));
        assertEquals(expected, recordedUnder(id, folder), message);
    }

    private static List<String> recordedUnder(long id, Path folder) {
        var record = Tx.run(() -> McpServer.<McpServer>findById(id).savedProjectFiles);
        if (record == null) return List.of("no record");
        var paths = new ArrayList<String>();
        JsonParser.parseString(record).getAsJsonObject().keySet().forEach(p -> {
            if (p.startsWith(folder + "/")) paths.add(p);
        });
        return paths;
    }

    // ==================== helpers ====================

    private void login() {
        var body = """
                {"username": "admin", "password": "changeme"}
                """;
        var response = POST("/api/auth/login", "application/json", body);
        assertIsOk(response);
    }

    private JsonObject created(String body) {
        var resp = POST("/api/mcp-servers", "application/json", body);
        assertIsOk(resp);
        return JsonParser.parseString(getContent(resp)).getAsJsonObject();
    }

    /** The row's stored config once a fresh Tx sees the update that renamed it to {@code name}. */
    private static String storedConfig(long id, String name) {
        awaitCommitted(() -> name.equals(Tx.run(() -> McpServer.<McpServer>findById(id).name)),
                "the update never became visible to a fresh Tx");
        return Tx.run(() -> McpServer.<McpServer>findById(id).configJson);
    }

    private String createHttpServer(String name, String url, boolean enabled) {
        var resp = POST("/api/mcp-servers", "application/json", """
                {"name":"%s","enabled":%s,"transport":"HTTP","url":"%s"}
                """.formatted(name, enabled, url));
        assertIsOk(resp);
        var matcher = Pattern.compile("\"id\":(\\d+)").matcher(getContent(resp));
        return matcher.find() ? matcher.group(1) : null;
    }

    /** Waits until {@code cond}, evaluated in a fresh committed Tx, holds — up to
     *  10s — then returns; fails with {@code msg} if it never does. Defends against
     *  the rare cross-connection commit-visibility lag (a commit not yet visible
     *  to another connection). Normally returns on the first read with no pause. */
    private static void awaitCommitted(Callable<Boolean> cond, String msg) {
        awaitCommitted(cond, () -> msg);
    }

    private static void awaitCommitted(Callable<Boolean> cond,
                                       Supplier<String> msg) {
        // 10s, not 2s (JCLAW-615 follow-up): the barrier polls every 10ms and
        // returns on the first success, so a generous deadline costs nothing
        // when timing is healthy — but 2s expired on a heavily loaded box.
        AwaitFixture.await().atMost(Duration.ofSeconds(10))
                .untilAsserted(() -> assertEquals(Boolean.TRUE, Tx.run(cond::call), msg));
    }

    /** What stop()'s cleanup left behind. It logs and swallows a failed delete, and skips the sweep while
     *  EventLogger's shutdown latch is set (JCLAW-1454), so a timeout names which it was. */
    private static String cleanupDiagnostics() {
        EventLogger.flush();
        boolean latchSet = EventLogger.isShuttingDown();
        return Tx.run(() -> {
            // clearAllowlistAndAudit saves its audit row directly, bypassing EventLogger, so only the table holds it.
            List<EventLog> events = EventLog.find("category = ?1 and message like ?2",
                    "MCP_TOOL_UNREGISTER", "%'clean'%").fetch();
            return "rows left %d, unregister events %s, shutdown latch set %s".formatted(
                    AgentSkillAllowedTool.count("skillName = ?1", "mcp:clean"),
                    events.stream().map(e -> e.level + " " + e.message).toList(), latchSet);
        });
    }
}
