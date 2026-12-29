import agents.ToolContext;
import com.google.gson.JsonParser;
import controllers.RequestPrincipal;
import models.Agent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.mvc.Http;
import play.test.FunctionalTest;
import services.AgentService;
import services.ConfigService;
import services.ConversationDeletionCascade;
import services.ConversationService;
import services.Tx;
import services.WorkspaceFiles;
import tools.ShellExecTool;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Supplier;

/**
 * {@code /api/processes} (JCLAW-1565): the operator reaches every agent's background processes, an
 * agent only its own. No {@code Fixtures.deleteDatabase}: every row here belongs to an agent this class names.
 * Its sleep commands are its own: {@code BackgroundProcessesTest} kills {@code sleep 4751} to {@code 4763} in any
 * JVM, and Gradle's test task can run the two classes at once.
 */
class ApiProcessesControllerTest extends FunctionalTest {

    private final List<String> agentNames = new ArrayList<>();
    private Long callerId;
    private long callerPid;
    private long alienPid;

    @BeforeEach
    void seed() {
        // shell.sandbox and the allowlist are process-global and read on every exec.
        ShellSandboxDefaults.resetUnconfined();
        AuthFixture.seedAdminPassword("changeme");
        var suffix = String.valueOf(System.nanoTime() % 1_000_000_000L);
        var callerName = "procapi-caller-" + suffix;
        var alienName = "procapi-alien-" + suffix;
        agentNames.add(callerName);
        agentNames.add(alienName);
        callerId = Tx.run(() -> {
            ConfigService.set("shell.allowlist", "sleep,echo");
            agentNamed(alienName);
            return agentNamed(callerName).id;
        });
        callerPid = startInBackground(callerName, "sleep 4771");
        alienPid = startInBackground(alienName, "sleep 4772");
    }

    @AfterEach
    void cleanUp() throws IOException {
        clearCookies();
        sleepers("sleep 4771", "sleep 4772", "sleep 4773").forEach(ProcessHandle::destroyForcibly);
        for (var name : agentNames) {
            Tx.run(() -> {
                var agent = Agent.findByName(name);
                if (agent != null) AgentService.delete(agent);
                return null;
            });
            LinkedWorkspaceFixture.deleteTree(WorkspaceFiles.workspacePathAsNamed(name));
        }
        agentNames.clear();
        ShellSandboxDefaults.reset();
    }

    @Test
    void theOperatorListsAndStopsAnyAgentsProcess() {
        login();
        var listed = pids(GET("/api/processes"));
        assertTrue(listed.contains(callerPid) && listed.contains(alienPid), "both agents' processes: " + listed);

        assertIsOk(POST("/api/processes/" + alienPid + "/stop", "application/json", ""));
        awaitGone("sleep 4772");
        assertIsNotFound(POST("/api/processes/" + alienPid + "/stop", "application/json", ""));
        assertIsNotFound(POST("/api/processes/" + ProcessHandle.current().pid() + "/stop", "application/json", ""));
    }

    @Test
    void anAgentReachesOnlyItsOwnProcesses() {
        var listed = pids(asAgent(() -> GET(agentRequest(callerId), "/api/processes")));
        assertTrue(listed.contains(callerPid), "its own process: " + listed);
        assertFalse(listed.contains(alienPid), "never another agent's: " + listed);

        var refused = asAgent(() -> POST(agentRequest(callerId), "/api/processes/" + alienPid + "/stop",
                "application/json", ""));
        assertIsNotFound(refused);
        assertEquals(1, sleepers("sleep 4772").size(), "a refused stop stops nothing");
    }

    /** The other agent's commands are no more its own where its workspace is a link to that agent's (JF-1568). */
    @Test
    void anAgentWhoseWorkspaceIsALinkToAnotherAgentsReachesNoneOfItsProcesses() throws IOException {
        var link = WorkspaceFiles.workspacePathAsNamed(agentNames.getFirst());
        var theirs = WorkspaceFiles.workspacePathAsNamed(agentNames.getLast());
        LinkedWorkspaceFixture.deleteTree(link);
        Files.createSymbolicLink(link, theirs);
        var stop = "/api/processes/" + alienPid + "/stop";

        assertAnswersTheReason(link, theirs, asAgent(() -> GET(agentRequest(callerId), "/api/processes")));
        assertAnswersTheReason(link, theirs, asAgent(() -> POST(agentRequest(callerId), stop, "application/json", "")));
        assertEquals(1, sleepers("sleep 4772").size(), "a refused stop stops nothing");

        login();
        var listed = pids(GET("/api/processes"));
        assertTrue(listed.contains(alienPid), "the operator still sees it: " + listed);
        assertIsOk(POST(stop, "application/json", ""));
        awaitGone("sleep 4772");
    }

    private void assertAnswersTheReason(Path link, Path theirs, Http.Response response) {
        assertEquals(409, response.status.intValue(), getContent(response));
        var body = JsonParser.parseString(getContent(response)).getAsJsonObject();
        assertEquals("workspace_refused", body.get("code").getAsString());
        assertEquals(LinkedWorkspaceFixture.intoAnothers(link, theirs, agentNames.getLast()) + ".",
                body.get("message").getAsString());
    }

    @Test
    void deletingAConversationStopsWhatItsCommandsLeftRunning() {
        var callerName = agentNames.getFirst();
        Long conversationId = Tx.run(() -> ConversationService.create(Agent.findByName(callerName), "web", "procapi").id);
        startInBackground(callerName, "sleep 4773", conversationId);

        // The stop runs after the delete commits, on the committing thread.
        Tx.run(() -> ConversationDeletionCascade.deleteByIds(List.of(conversationId)));

        awaitGone("sleep 4773");
        assertEquals(1, sleepers("sleep 4771").size(), "a process from no deleted conversation keeps running");
    }

    private static long startInBackground(String agentName, String command) {
        return startInBackground(agentName, command, null);
    }

    private static long startInBackground(String agentName, String command, Long conversationId) {
        Tx.run(() -> ToolContext.withScope(conversationId, null, () -> new ShellExecTool().execute(
                "{\"command\": \"" + command + " & echo started\"}", Agent.findByName(agentName))));
        return AwaitFixture.await().atMost(Duration.ofSeconds(10)).alias(command + " started")
                .until(() -> sleepers(command), found -> !found.isEmpty()).getFirst().pid();
    }

    private static List<Long> pids(Http.Response response) {
        assertIsOk(response);
        return JsonParser.parseString(getContent(response)).getAsJsonArray().asList().stream()
                .map(entry -> entry.getAsJsonObject().get("pid").getAsLong()).toList();
    }

    private static void awaitGone(String command) {
        AwaitFixture.await().atMost(Duration.ofSeconds(5))
                .untilAsserted(() -> assertEquals(List.of(), sleepers(command), command + " was stopped"));
    }

    private static List<ProcessHandle> sleepers(String... commands) {
        return ProcessHandle.allProcesses()
                .filter(ProcessHandle::isAlive)
                .filter(h -> h.info().commandLine()
                        .filter(c -> Arrays.stream(commands).anyMatch(c::endsWith)).isPresent())
                .toList();
    }

    private static Agent agentNamed(String name) {
        var agent = new Agent();
        agent.name = name;
        agent.modelProvider = "openrouter";
        agent.modelId = "gpt-4.1";
        agent.enabled = true;
        agent.save();
        return agent;
    }

    private void login() {
        clearCookies();
        assertIsOk(POST("/api/auth/login", "application/json",
                "{\"username\": \"admin\", \"password\": \"changeme\"}"));
    }

    private static Http.Request agentRequest(Long agentId) {
        var request = newRequest();
        var token = AuthFixture.seedBearerToken();
        request.headers.put("authorization", new Http.Header("authorization", "Bearer " + token));
        request.headers.put(RequestPrincipal.AGENT_ID_HEADER,
                new Http.Header(RequestPrincipal.AGENT_ID_HEADER, String.valueOf(agentId)));
        return request;
    }

    /** A bearer call leaves an agent-principal cookie in the JVM-global jar; clear it so no sibling inherits it. */
    private Http.Response asAgent(Supplier<Http.Response> call) {
        try {
            return call.get();
        } finally {
            clearCookies();
        }
    }
}
