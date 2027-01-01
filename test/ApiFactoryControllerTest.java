import com.google.gson.JsonParser;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import play.Play;
import play.mvc.Http;
import play.test.FunctionalTest;
import services.EventLogger;
import services.factory.FactoryHome;
import services.factory.FactoryProcess;
import services.factory.FactoryStatus;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * The Software Factory control routes (JCLAW-1392), driven over HTTP with a fake command runner
 * and a temporary factory home — never real docker, never the real {@code ~/.jclaw-factory}.
 */
class ApiFactoryControllerTest extends FunctionalTest {

    @TempDir
    Path dir;

    private Path home;

    private final FakeRunner runner = new FakeRunner();

    @BeforeEach
    void setup() throws IOException {
        AuthFixture.seedAdminPassword("changeme");
        home = Files.createDirectory(dir.resolve(".jclaw-factory"));
        FactoryHome.setHomeForTest(home);
        FactoryProcess.setRunnerForTest(runner);
        FactoryStatus.clearCache();
        clearCookies();
    }

    @AfterEach
    void clearSeams() {
        FactoryHome.setHomeForTest(null);
        FactoryProcess.setRunnerForTest(null);
        clearCookies();
    }

    /** Records every command and working directory; replies by the longest matching prefix. */
    static final class FakeRunner implements FactoryProcess.Runner {
        final List<List<String>> calls = new ArrayList<>();
        final List<File> dirs = new ArrayList<>();
        final Map<String, FactoryProcess.ExecResult> replies = new LinkedHashMap<>();

        @Override
        public synchronized FactoryProcess.ExecResult run(List<String> command, File workDir, Duration timeout) {
            calls.add(command);
            dirs.add(workDir);
            var joined = String.join(" ", command);
            return replies.entrySet().stream()
                    .filter(e -> joined.startsWith(e.getKey()))
                    .max((a, b) -> a.getKey().length() - b.getKey().length())
                    .map(Map.Entry::getValue)
                    .orElseGet(() -> new FactoryProcess.ExecResult(0, "ok\n", false));
        }

        boolean ranPrefix(String prefix) {
            return calls.stream().anyMatch(c -> String.join(" ", c).startsWith(prefix));
        }
    }

    private void login() {
        clearCookies();
        assertIsOk(POST("/api/auth/login", "application/json",
                "{\"username\": \"admin\", \"password\": \"changeme\"}"));
    }

    private void install() throws Exception {
        Files.writeString(home.resolve(".env"), "x");
        Files.writeString(home.resolve("jira.env"), "x");
    }

    private static String installer() {
        return new File(Play.applicationPath, ".sandcastle/install-agent.sh").toPath().toString();
    }

    private static String sandboxName() {
        return "sandcastle-" + UUID.randomUUID();
    }

    private static List<EventLogger.Captured> eventsNaming(String messageFragment, Runnable requests) {
        return EventLogger.captureMatchingForTest(e -> e.message().contains(messageFragment), _ -> requests.run());
    }

    private static long factoryRows(List<EventLogger.Captured> events, String level) {
        return events.stream()
                .filter(e -> e.category().equals("factory") && e.level().equals(level)
                        && e.message().startsWith("Operator "))
                .count();
    }

    // --- harness ---

    @Test
    void harnessStartRunsTheInstallerInTheCheckout() throws Exception {
        install();
        login();
        runner.replies.put(installer(), new FactoryProcess.ExecResult(0, "loaded com.jclaw.factory\n", false));
        var resp = POST("/api/factory/harness/start", "application/json", "{}");
        assertIsOk(resp);
        var body = getContent(resp);
        assertTrue(body.contains("\"exitCode\":0"), body);
        assertTrue(body.contains("\"timedOut\":false"), body);
        assertTrue(body.contains("loaded com.jclaw.factory"), body);
        assertEquals(List.of(List.of(installer())), runner.calls);
        assertEquals(Play.applicationPath, runner.dirs.getFirst());
    }

    @Test
    void harnessStopRunsTheInstallerWithRemove() throws Exception {
        install();
        login();
        assertIsOk(POST("/api/factory/harness/stop", "application/json", "{}"));
        assertEquals(List.of(List.of(installer(), "--remove")), runner.calls);
    }

    @Test
    void harnessRoutesRefuseWhenNotInstalled() throws Exception {
        login();
        for (var present : List.of(".env", "jira.env")) {
            Files.deleteIfExists(home.resolve(".env"));
            Files.deleteIfExists(home.resolve("jira.env"));
            Files.writeString(home.resolve(present), "x");
            for (var url : List.of("/api/factory/harness/start", "/api/factory/harness/stop")) {
                var resp = POST(url, "application/json", "{}");
                assertStatus(409, resp);
                assertTrue(getContent(resp).contains("\"conflict\""), present + ": " + getContent(resp));
            }
        }
        assertTrue(runner.calls.isEmpty(), runner.calls::toString);
    }

    @Test
    void aFailedOrTimedOutCommandIsStillA200() throws Exception {
        install();
        login();
        runner.replies.put(installer() + " --remove", new FactoryProcess.ExecResult(1, "boom\n", false));
        var failed = POST("/api/factory/harness/stop", "application/json", "{}");
        assertIsOk(failed);
        assertTrue(getContent(failed).contains("\"exitCode\":1"), getContent(failed));

        runner.replies.put(installer(), new FactoryProcess.ExecResult(-1, "", true));
        var timedOut = POST("/api/factory/harness/start", "application/json", "{}");
        assertIsOk(timedOut);
        assertTrue(getContent(timedOut).contains("\"exitCode\":-1"), getContent(timedOut));
        assertTrue(getContent(timedOut).contains("\"timedOut\":true"), getContent(timedOut));
    }

    // --- gateway ---

    @Test
    void pauseAndResumeReachTheGatewayOfEveryRepository() {
        login();
        runner.replies.put("docker ps", new FactoryProcess.ExecResult(0, """
                jclaw-factory-gateway-jclaw
                sandcastle-0a1b2c3d-0000-0000-0000-000000000000
                other-factory-gateway-jclaw
                jclaw-factory-gateway-ontology
                """, false));
        var pause = POST("/api/factory/gateway/pause", "application/json", "{}");
        assertIsOk(pause);
        assertTrue(getContent(pause).contains("stories already running will fail"), getContent(pause));
        assertIsOk(POST("/api/factory/gateway/resume", "application/json", "{}"));
        assertEquals(List.of(
                List.of("docker", "stop", "jclaw-factory-gateway-jclaw", "jclaw-factory-gateway-ontology"),
                List.of("docker", "start", "jclaw-factory-gateway-jclaw", "jclaw-factory-gateway-ontology")), stopsAndStarts());
    }

    @Test
    void pauseWithNoGatewayIsRefusedAndADockerThatIsDownGivesItsOwnReason() {
        login();
        var none = POST("/api/factory/gateway/pause", "application/json", "{}");
        assertStatus(409, none);
        assertTrue(getContent(none).contains("Cannot pause the factory: it has no gateway yet"), getContent(none));

        runner.replies.put("docker ps", new FactoryProcess.ExecResult(1, "Cannot connect to the Docker daemon\n", false));
        var down = POST("/api/factory/gateway/resume", "application/json", "{}");
        assertIsOk(down);
        assertTrue(getContent(down).contains("Cannot connect to the Docker daemon"), getContent(down));
        assertEquals(List.of(), stopsAndStarts());
    }

    private List<List<String>> stopsAndStarts() {
        return runner.calls.stream().filter(c -> List.of("stop", "start").contains(c.get(1))).toList();
    }

    @Test
    void aFailedOrTimedOutPauseSaysSo() {
        login();
        runner.replies.put("docker ps", new FactoryProcess.ExecResult(0, "jclaw-factory-gateway-jclaw\n", false));
        runner.replies.put("docker stop jclaw-factory-gateway-jclaw", new FactoryProcess.ExecResult(1, "no such container\n", false));
        var failed = getContent(POST("/api/factory/gateway/pause", "application/json", "{}"));
        assertTrue(failed.contains("The command failed with exit code 1."), failed);
        assertFalse(failed.contains("Gateway paused"), failed);

        runner.replies.put("docker stop jclaw-factory-gateway-jclaw", new FactoryProcess.ExecResult(-1, "", true));
        var timedOut = getContent(POST("/api/factory/gateway/pause", "application/json", "{}"));
        assertTrue(timedOut.contains("The command timed out."), timedOut);
    }

    // --- sandboxes ---

    private static FactoryProcess.ExecResult mounts(String worktree) {
        var clone = "/Users/op/.jclaw-factory/repositories/jclaw/clone";
        return new FactoryProcess.ExecResult(0,
                clone + "/.sandcastle/worktrees/" + worktree + "\n" + clone + "/.git\n", false);
    }

    @Test
    void sandboxStopNamesTheStoryWhoseWorktreeItMounts() {
        var name = sandboxName();
        runner.replies.put("docker ps", new FactoryProcess.ExecResult(0, "  " + name + "\n", false));
        runner.replies.put("docker inspect", mounts("agent-jclaw-JF-7"));
        login();
        var events = eventsNaming(name, () -> {
            var resp = POST("/api/factory/sandboxes/" + name + "/stop", "application/json", "{}");
            assertIsOk(resp);
            var body = getContent(resp);
            assertTrue(body.contains("\"story\":\"jclaw-JF-7\""), body);
            assertTrue(body.contains("Story jclaw-JF-7 will fail."), body);
        });
        assertTrue(String.join(" ", runner.calls.get(1)).startsWith("docker inspect"), runner.calls::toString);
        assertEquals(List.of("docker", "stop", name), runner.calls.getLast());
        assertEquals(1, factoryRows(events, "INFO"));
    }

    @Test
    void aSandboxHoldingNoStoryStillStops() {
        var name = sandboxName();
        runner.replies.put("docker ps", new FactoryProcess.ExecResult(0, name + "\n", false));
        runner.replies.put("docker inspect", mounts("factory-plan"));
        login();
        var resp = POST("/api/factory/sandboxes/" + name + "/stop", "application/json", "{}");
        assertIsOk(resp);
        var body = getContent(resp);
        assertTrue(body.contains("\"story\":null"), body);
        assertTrue(body.contains("No story ran in this sandbox."), body);
        assertTrue(runner.ranPrefix("docker stop " + name));
    }

    @Test
    void aFailedSandboxStopSaysSoAndStillNamesTheStory() {
        var name = sandboxName();
        runner.replies.put("docker ps", new FactoryProcess.ExecResult(0, name + "\n", false));
        runner.replies.put("docker inspect", mounts("factory-land-jclaw-GH-12"));
        runner.replies.put("docker stop", new FactoryProcess.ExecResult(1, "daemon error\n", false));
        login();
        var resp = POST("/api/factory/sandboxes/" + name + "/stop", "application/json", "{}");
        assertIsOk(resp);
        var body = getContent(resp);
        assertTrue(body.contains("The command failed with exit code 1."), body);
        assertFalse(body.contains("will fail"), body);
        assertTrue(body.contains("\"story\":\"jclaw-GH-12\""), body);
    }

    @Test
    void sandboxStopRefusesAnyOtherNameWithoutCallingDocker() {
        login();
        var uuid = UUID.randomUUID().toString();
        var events = eventsNaming("sandcastle-" + uuid + "x", () -> {
            for (var name : List.of("sandcastle-abc", "foo", "sandcastle-" + uuid + "x", "jclaw-factory-gateway-jclaw")) {
                var resp = POST("/api/factory/sandboxes/" + name + "/stop", "application/json", "{}");
                assertStatus(404, resp);
                assertTrue(getContent(resp).contains("\"not_found\""), getContent(resp));
            }
        });
        assertTrue(runner.calls.isEmpty(), runner.calls::toString);
        assertEquals(1, factoryRows(events, "WARN"));
    }

    @Test
    void sandboxStopRefusesAContainerDockerDoesNotListAsRunning() {
        var name = sandboxName();
        // A prefix match on the filter is not the container itself.
        runner.replies.put("docker ps", new FactoryProcess.ExecResult(0, name + "-other\n", false));
        login();
        assertStatus(404, POST("/api/factory/sandboxes/" + name + "/stop", "application/json", "{}"));
        assertFalse(runner.ranPrefix("docker stop"), runner.calls::toString);
    }

    // --- settings ---

    @Test
    void settingsGetShowsValuesAndDefaults() throws Exception {
        login();
        var missing = getContent(GET("/api/factory/settings"));
        assertTrue(missing.contains("{\"key\":\"FACTORY_MAX_PARALLEL\",\"value\":\"2\",\"defaultValue\":\"2\",\"set\":false}"),
                missing);

        Files.writeString(home.resolve("settings.env"), "FACTORY_MAX_PARALLEL=4\nFACTORY_CPUS=6\n");
        var resp = GET("/api/factory/settings");
        assertIsOk(resp);
        var body = getContent(resp);
        assertTrue(body.contains("{\"key\":\"FACTORY_MAX_PARALLEL\",\"value\":\"4\",\"defaultValue\":\"2\",\"set\":true}"), body);
        assertFalse(body.contains("FACTORY_CPUS"), body);
        assertTrue(body.contains("{\"key\":\"FACTORY_POLL_SECONDS\",\"value\":\"120\",\"defaultValue\":\"120\",\"set\":false}"), body);
        assertTrue(body.contains("{\"key\":\"FACTORY_MODEL\",\"value\":\"claude-opus-5-5\",\"defaultValue\":\"claude-opus-5-5\",\"set\":false}"), body);
    }

    @Test
    void settingsPutRewritesTheFileKeepingWhatItDoesNotManage() throws Exception {
        var file = home.resolve("settings.env");
        Files.writeString(file, "# mine\nFACTORY_MAX_PARALLEL=2\nOTHER=1\n");
        login();
        var resp = PUT("/api/factory/settings", "application/json",
                "{\"FACTORY_MAX_PARALLEL\":\"3\",\"FACTORY_POLL_SECONDS\":60}");
        assertIsOk(resp);
        var body = getContent(resp);
        assertTrue(body.contains("The harness applies changes once it is idle."), body);
        assertTrue(body.contains("{\"key\":\"FACTORY_MAX_PARALLEL\",\"value\":\"3\",\"defaultValue\":\"2\",\"set\":true}"), body);
        assertEquals("# mine\nFACTORY_MAX_PARALLEL=3\nOTHER=1\nFACTORY_POLL_SECONDS=60\n", Files.readString(file));
    }

    @Test
    void settingsPutRefusesInvalidBodiesAndLeavesTheFileUntouched() throws Exception {
        var file = home.resolve("settings.env");
        var original = "FACTORY_MAX_PARALLEL=4\n";
        Files.writeString(file, original);
        login();
        for (var body : List.of(
                "{\"FACTORY_HOME\":\"/tmp\"}",
                "{\"FACTORY_MAX_PARALLEL\":\"0\"}",
                "{\"FACTORY_MAX_PARALLEL\":-1}",
                "{\"FACTORY_POLL_SECONDS\":1.5}",
                "{\"FACTORY_POLL_SECONDS\":\"abc\"}",
                "{\"FACTORY_POLL_SECONDS\":\" 2\"}",
                "{\"FACTORY_MAX_PARALLEL\":2147483648}",
                "{\"FACTORY_MODEL\":\"  \"}",
                "{\"FACTORY_CPUS\":6}",
                "{\"FACTORY_MAX_PARALLEL\":{}}",
                "[1]",
                "not json",
                "{}")) {
            var resp = PUT("/api/factory/settings", "application/json", body);
            assertStatus(400, resp);
            assertTrue(getContent(resp).contains("\"invalid_request\""), body + " -> " + getContent(resp));
            assertEquals(original, Files.readString(file), body);
        }
        assertTrue(getContent(PUT("/api/factory/settings", "application/json", "{\"FACTORY_CPUS\":6}"))
                .contains("FACTORY_CPUS is not a factory setting"));
    }

    @Test
    void settingsPutAnswers500WhenTheFileCannotBeWritten() throws Exception {
        Files.createDirectory(home.resolve("settings.env"));
        login();
        var resp = PUT("/api/factory/settings", "application/json", "{\"FACTORY_MAX_PARALLEL\":3}");
        assertStatus(500, resp);
        assertTrue(getContent(resp).contains("\"internal_error\""), getContent(resp));
        assertFalse(getContent(resp).contains("applies changes once it is idle"), getContent(resp));
    }

    @Test
    void settingsPutRefusesWhenTheHomeDoesNotExist() {
        var absent = home.resolve("absent");
        FactoryHome.setHomeForTest(absent);
        login();
        var resp = PUT("/api/factory/settings", "application/json", "{\"FACTORY_MAX_PARALLEL\":3}");
        assertStatus(409, resp);
        assertFalse(Files.exists(absent));
    }

    // --- auth ---

    @Test
    void anUnauthenticatedRequestIs401() {
        assertStatus(401, POST("/api/factory/gateway/pause", "application/json", "{}"));
        assertStatus(401, GET("/api/factory/settings"));
        assertTrue(runner.calls.isEmpty());
    }

    @Test
    void theAgentPrincipalIsRefusedOnEveryRoute() throws Exception {
        install();
        var name = sandboxName();
        runner.replies.put("docker ps", new FactoryProcess.ExecResult(0, name + "\n", false));
        for (var url : List.of("/api/factory/harness/start", "/api/factory/harness/stop",
                "/api/factory/gateway/pause", "/api/factory/gateway/resume",
                "/api/factory/sandboxes/" + name + "/stop")) {
            var resp = asAgent(() -> POST(agentRequest(), url, "application/json", "{}"));
            assertStatus(403, resp);
            assertTrue(getContent(resp).contains("operator_only"), url + ": " + getContent(resp));
        }
        for (var url : List.of("/api/factory/settings", "/api/factory",
                "/api/factory/stories/jclaw-JF-7/logs/jclaw-JF-7-implement.log")) {
            assertStatus(403, asAgent(() -> GET(agentRequest(), url)));
        }
        var put = asAgent(() -> PUT(agentRequest(), "/api/factory/settings", "application/json",
                "{\"FACTORY_MAX_PARALLEL\":3}"));
        assertStatus(403, put);
        assertTrue(runner.calls.isEmpty(), runner.calls::toString);
        assertFalse(Files.exists(home.resolve("settings.env")));
    }

    // --- status and story logs (JCLAW-1391) ---

    private void storyBoard() throws Exception {
        var repository = home.resolve("repositories/jclaw");
        Files.createDirectories(repository.resolve("logs"));
        Files.writeString(home.resolve("served.json"), """
                {"schema": 1, "repositories": [{"name": "jclaw", "board": "repositories/jclaw/board.json"}]}
                """);
        Files.writeString(repository.resolve("board.json"), """
                {"schema": 1, "updatedAt": "2026-10-05T09:12:44.120Z",
                 "harness": {"pid": 4242, "startedAt": "2026-10-05T08:00:01.002Z", "main": null},
                 "stories": [{"key": "jclaw-JF-7", "summary": "s", "source": "jira", "autoMerge": false,
                              "state": "review", "since": "2026-10-05T08:31:40.007Z",
                              "logs": ["jclaw-JF-7-implement.log", "../../../.env"]}],
                 "blockers": [{"key": "jclaw-JF-6", "summary": "u", "status": "In Progress", "reason": "labelled no-afk",
                               "blockedBy": ["jclaw-JF-5"]}]}
                """);
        Files.writeString(repository.resolve("logs/jclaw-JF-7-implement.log"), "built\n");
        Files.writeString(repository.resolve("logs/jclaw-JF-7-other.log"), "x");
        Files.writeString(home.resolve(".env"), "ANTHROPIC_API_KEY=sk-test");
    }

    @Test
    void statusReturnsTheBoard() throws Exception {
        storyBoard();
        login();
        var resp = GET("/api/factory");
        assertIsOk(resp);
        var body = getContent(resp);
        assertTrue(body.contains("\"installed\":true"), body);
        assertTrue(body.contains("\"key\":\"jclaw-JF-7\""), body);
        assertTrue(body.contains("\"state\":\"review\""), body);
        var repositories = JsonParser.parseString(body).getAsJsonObject().getAsJsonArray("repositories");
        assertEquals(1, repositories.size());
        var board = repositories.get(0).getAsJsonObject().getAsJsonObject("board");
        var story = board.getAsJsonArray("stories").get(0).getAsJsonObject();
        assertEquals("[]", story.get("blockedBy").toString());
        assertEquals("jclaw", story.get("repository").getAsString());
        assertEquals("[{\"key\":\"jclaw-JF-6\",\"ticket\":\"JF-6\",\"repository\":\"jclaw\",\"summary\":\"u\",\"status\":\"In Progress\","
                + "\"reason\":\"labelled no-afk\",\"blockedBy\":[\"jclaw-JF-5\"]}]", board.get("blockers").toString());
        assertFalse(body.contains("sk-test"), body);
    }

    @Test
    void storyLogServesAListedLog() throws Exception {
        storyBoard();
        login();
        var resp = GET("/api/factory/stories/jclaw-JF-7/logs/jclaw-JF-7-implement.log");
        assertIsOk(resp);
        var body = getContent(resp);
        assertTrue(body.contains("\"text\":\"built\\n\""), body);
        assertTrue(body.contains("\"size\":6"), body);
        assertTrue(body.contains("\"modifiedAt\""), body);
    }

    @Test
    void storyLogIs404ForAnythingTheBoardDoesNotListOrThatLeavesTheLogsDirectory() throws Exception {
        storyBoard();
        login();
        for (var path : List.of("jclaw-JF-7/logs/jclaw-JF-7-other.log", "jclaw-JF-8/logs/jclaw-JF-7-implement.log",
                "jclaw-JF-7/logs/..%2F..%2F..%2F.env", "jclaw-JF-7/logs/%2E%2E%2F%2E%2E%2F%2E%2E%2F.env", "jclaw-JF-7/logs/.env",
                "jclaw-JF-7/logs/jira.env", "jclaw-JF-7/logs/..")) {
            var resp = GET("/api/factory/stories/" + path);
            assertStatus(404, resp);
            assertFalse(getContent(resp).contains("sk-test"), path);
        }
    }

    @Test
    void aControlActionDropsTheCachedProbes() {
        login();
        runner.replies.put("docker ps", new FactoryProcess.ExecResult(0, "jclaw-factory-gateway-jclaw\n", false));
        FactoryStatus.current("Mac OS X");
        assertIsOk(POST("/api/factory/gateway/pause", "application/json", "{}"));
        var before = runner.calls.stream().filter(c -> String.join(" ", c).startsWith("docker ps")).count();
        FactoryStatus.current("Mac OS X");
        var after = runner.calls.stream().filter(c -> String.join(" ", c).startsWith("docker ps")).count();
        assertEquals(before + 1, after, runner.calls::toString);
    }

    private Http.Response asAgent(Supplier<Http.Response> call) {
        try {
            return call.get();
        } finally {
            clearCookies();
        }
    }

    private static Http.Request agentRequest() {
        var request = newRequest();
        var token = AuthFixture.seedBearerToken();
        request.headers.put("authorization", new Http.Header("authorization", "Bearer " + token));
        return request;
    }
}
