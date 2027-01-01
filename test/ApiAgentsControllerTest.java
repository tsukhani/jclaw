import agents.SkillLoader;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import llm.ProviderRegistry;
import mcp.McpAllowlist;
import models.Agent;
import models.AgentSkillAllowedTool;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import play.Play;
import play.db.jpa.JPA;
import play.mvc.Http.Response;
import play.test.Fixtures;
import play.test.FunctionalTest;
import services.AgentService;
import services.ConfigService;
import services.PersonaFileApprovals;
import services.Tx;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.HttpCookie;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Functional HTTP tests for {@code ApiAgentsController} covering the surface
 * NOT exercised by {@link ControllerApiTest}: workspace file endpoints,
 * effective-shell-allowlist, non-web prompt-breakdown channels, and the main
 * agent invariants (cannot delete, cannot disable, cannot rename away).
 *
 * <p>{@code ControllerApiTest} owns the slug-validation matrix and basic CRUD;
 * this file deliberately avoids those scenarios to keep the suite DRY.
 */
class ApiAgentsControllerTest extends FunctionalTest {

    @BeforeEach
    void setup() {
        Fixtures.deleteDatabase();
        AuthFixture.seedAdminPassword("changeme");
    }

    // The registry caches for 60 s past deleteDatabase, so a provider registered here would still serve the classes after this one.
    @AfterEach
    void unregisterFallbackProvider() {
        ConfigService.delete("provider.together.baseUrl");
        ConfigService.delete("provider.together.apiKey");
        ConfigService.delete("provider.together.models");
        ProviderRegistry.refresh();
    }

    // --- Auth + helpers ---

    private void login() {
        var body = """
                {"username": "admin", "password": "changeme"}
                """;
        var response = POST("/api/auth/login", "application/json", body);
        assertIsOk(response);
    }

    private String createAgent(String name) {
        var body = """
                {"name": "%s", "modelProvider": "openrouter", "modelId": "gpt-4.1"}
                """.formatted(name);
        var resp = POST("/api/agents", "application/json", body);
        assertIsOk(resp);
        return extractId(getContent(resp));
    }

    /**
     * Seed the singleton "main" agent directly via the model, bypassing the
     * controller's create-time reservation.
     */
    private Long createMainAgent() {
        return createAgentNamed(Agent.MAIN_AGENT_NAME);
    }

    private Long createAgentNamed(String name) {
        return Tx.run(() -> {
            var main = new Agent();
            main.name = name;
            main.modelProvider = "openrouter";
            main.modelId = "gpt-4.1";
            main.enabled = true;
            main.save();
            return main.id;
        });
    }

    private String extractId(String json) {
        var matcher = Pattern.compile("\"id\":(\\d+)").matcher(json);
        return matcher.find() ? matcher.group(1) : null;
    }

    // =====================
    // JF-1157: per-agent vision and captions switches
    // =====================

    @Test
    void anAgentStartsWithVisionAndCaptionsOnAndAPartialPutTurnsEachOffAlone() {
        login();
        var id = createAgent("media-switches");
        assertEquals(List.of(true, true), mediaSwitches(getContent(GET("/api/agents/" + id))));

        assertIsOk(PUT("/api/agents/" + id, "application/json", "{\"visionEnabled\":false}"));
        assertEquals(List.of(false, true), mediaSwitches(getContent(GET("/api/agents/" + id))));

        assertIsOk(PUT("/api/agents/" + id, "application/json", "{\"captionsEnabled\":false}"));
        assertEquals(List.of(false, false), mediaSwitches(getContent(GET("/api/agents/" + id))));

        assertIsOk(PUT("/api/agents/" + id, "application/json", "{\"description\":\"unrelated\"}"));
        assertEquals(List.of(false, false), mediaSwitches(getContent(GET("/api/agents/" + id))),
                "a PUT that names neither switch leaves both as stored");

        assertIsOk(PUT("/api/agents/" + id, "application/json", "{\"visionEnabled\":true,\"captionsEnabled\":true}"));
        assertEquals(List.of(true, true), mediaSwitches(getContent(GET("/api/agents/" + id))));
        var stored = Tx.run(() -> Agent.<Agent>findById(Long.valueOf(id)));
        assertEquals(List.of(true, true), List.of(stored.visionEnabled, stored.captionsEnabled));
    }

    @Test
    void anAgentCreatedWithItsSwitchesOffIsStoredWithThemOff() {
        login();
        var resp = POST("/api/agents", "application/json", """
                {"name": "media-created-off", "modelProvider": "openrouter", "modelId": "gpt-4.1",
                 "visionEnabled": false, "captionsEnabled": false}
                """);
        assertIsOk(resp);

        assertEquals(List.of(false, false), mediaSwitches(getContent(resp)));
        var id = Long.valueOf(extractId(getContent(resp)));
        var stored = Tx.run(() -> Agent.<Agent>findById(id));
        assertEquals(List.of(false, false), List.of(stored.visionEnabled, stored.captionsEnabled));
    }

    @Test
    void anAgentStartsWithAudioAndTranscriptionOnAndAPartialPutTurnsEachOffAlone() {
        login();
        var id = createAgent("audio-switches");
        assertEquals(List.of(true, true), audioSwitches(getContent(GET("/api/agents/" + id))));

        assertIsOk(PUT("/api/agents/" + id, "application/json", "{\"audioEnabled\":false}"));
        assertEquals(List.of(false, true), audioSwitches(getContent(GET("/api/agents/" + id))));

        assertIsOk(PUT("/api/agents/" + id, "application/json", "{\"transcriptionEnabled\":false}"));
        assertEquals(List.of(false, false), audioSwitches(getContent(GET("/api/agents/" + id))));
        assertEquals(List.of(true, true), mediaSwitches(getContent(GET("/api/agents/" + id))),
                "the picture switches are left as they were");

        assertIsOk(PUT("/api/agents/" + id, "application/json", "{\"description\":\"unrelated\"}"));
        assertEquals(List.of(false, false), audioSwitches(getContent(GET("/api/agents/" + id))),
                "a PUT that names neither switch leaves both as stored");

        assertIsOk(PUT("/api/agents/" + id, "application/json",
                "{\"audioEnabled\":true,\"transcriptionEnabled\":true}"));
        assertEquals(List.of(true, true), audioSwitches(getContent(GET("/api/agents/" + id))));
        var stored = Tx.run(() -> Agent.<Agent>findById(Long.valueOf(id)));
        assertEquals(List.of(true, true), List.of(stored.audioEnabled, stored.transcriptionEnabled));
    }

    @Test
    void anAgentCreatedWithItsAudioSwitchesOffIsStoredWithThemOff() {
        login();
        var resp = POST("/api/agents", "application/json", """
                {"name": "audio-created-off", "modelProvider": "openrouter", "modelId": "gpt-4.1",
                 "audioEnabled": false, "transcriptionEnabled": false}
                """);
        assertIsOk(resp);

        assertEquals(List.of(false, false), audioSwitches(getContent(resp)));
        var id = Long.valueOf(extractId(getContent(resp)));
        var stored = Tx.run(() -> Agent.<Agent>findById(id));
        assertEquals(List.of(false, false), List.of(stored.audioEnabled, stored.transcriptionEnabled));
    }

    @Test
    void anAgentStartsWithVideoAndVideoInterpretationOnAndAPartialPutTurnsEachOffAlone() {
        login();
        var id = createAgent("video-switches");
        assertEquals(List.of(true, true), videoSwitches(getContent(GET("/api/agents/" + id))));

        assertIsOk(PUT("/api/agents/" + id, "application/json", "{\"videoEnabled\":false}"));
        assertEquals(List.of(false, true), videoSwitches(getContent(GET("/api/agents/" + id))));

        assertIsOk(PUT("/api/agents/" + id, "application/json", "{\"videoInterpretationEnabled\":false}"));
        assertEquals(List.of(false, false), videoSwitches(getContent(GET("/api/agents/" + id))));
        assertEquals(List.of(true, true, true, true), List.of(mediaSwitches(getContent(GET("/api/agents/" + id))),
                audioSwitches(getContent(GET("/api/agents/" + id)))).stream().flatMap(List::stream).toList(),
                "the picture and audio switches are left as they were");

        assertIsOk(PUT("/api/agents/" + id, "application/json", "{\"description\":\"unrelated\"}"));
        assertEquals(List.of(false, false), videoSwitches(getContent(GET("/api/agents/" + id))),
                "a PUT that names neither switch leaves both as stored");

        assertIsOk(PUT("/api/agents/" + id, "application/json",
                "{\"videoEnabled\":true,\"videoInterpretationEnabled\":true}"));
        assertEquals(List.of(true, true), videoSwitches(getContent(GET("/api/agents/" + id))));
        var stored = Tx.run(() -> Agent.<Agent>findById(Long.valueOf(id)));
        assertEquals(List.of(true, true), List.of(stored.videoEnabled, stored.videoInterpretationEnabled));
    }

    @Test
    void anAgentCreatedWithItsVideoSwitchesOffIsStoredWithThemOff() {
        login();
        var resp = POST("/api/agents", "application/json", """
                {"name": "video-created-off", "modelProvider": "openrouter", "modelId": "gpt-4.1",
                 "videoEnabled": false, "videoInterpretationEnabled": false}
                """);
        assertIsOk(resp);

        assertEquals(List.of(false, false), videoSwitches(getContent(resp)));
        var id = Long.valueOf(extractId(getContent(resp)));
        var stored = Tx.run(() -> Agent.<Agent>findById(id));
        assertEquals(List.of(false, false), List.of(stored.videoEnabled, stored.videoInterpretationEnabled));
    }

    private static List<Boolean> videoSwitches(String agentJson) {
        var json = JsonParser.parseString(agentJson).getAsJsonObject();
        return List.of(json.get("videoEnabled").getAsBoolean(), json.get("videoInterpretationEnabled").getAsBoolean());
    }

    private static List<Boolean> audioSwitches(String agentJson) {
        var json = JsonParser.parseString(agentJson).getAsJsonObject();
        return List.of(json.get("audioEnabled").getAsBoolean(), json.get("transcriptionEnabled").getAsBoolean());
    }

    private static List<Boolean> mediaSwitches(String agentJson) {
        var json = JsonParser.parseString(agentJson).getAsJsonObject();
        return List.of(json.get("visionEnabled").getAsBoolean(), json.get("captionsEnabled").getAsBoolean());
    }

    // =====================
    // JCLAW-534: per-agent memory auto-capture settings
    // =====================

    @Test
    void memoryAutocaptureSettingsRoundTrip() {
        login();
        var id = createAgent("mem-roundtrip");

        // Default: enabled + inherited (effective model = the agent's default).
        var initial = getContent(GET("/api/agents/" + id));
        assertTrue(initial.contains("\"memoryAutocaptureEnabled\":true"), initial);
        assertTrue(initial.contains("\"memoryAutocaptureModelInherited\":true"), initial);
        assertTrue(initial.contains("\"memoryAutocaptureModel\":\"gpt-4.1\""), initial);

        var put = PUT("/api/agents/" + id, "application/json",
                "{\"memoryAutocaptureEnabled\":false,\"memoryAutocaptureProvider\":\"openrouter\","
                + "\"memoryAutocaptureModel\":\"cheap-model\"}");
        assertIsOk(put);
        var after = getContent(GET("/api/agents/" + id));
        assertTrue(after.contains("\"memoryAutocaptureEnabled\":false"), after);
        assertTrue(after.contains("\"memoryAutocaptureModelInherited\":false"), after);
        assertTrue(after.contains("\"memoryAutocaptureModel\":\"cheap-model\""), after);

        // Clearing the override (null) returns to inherit = the agent's default.
        var put2 = PUT("/api/agents/" + id, "application/json",
                "{\"memoryAutocaptureProvider\":null,\"memoryAutocaptureModel\":null}");
        assertIsOk(put2);
        var after2 = getContent(GET("/api/agents/" + id));
        assertTrue(after2.contains("\"memoryAutocaptureModelInherited\":true"), after2);
        assertTrue(after2.contains("\"memoryAutocaptureModel\":\"gpt-4.1\""), after2);
    }

    @Test
    void autocaptureProviderWithoutAModelIsRefused() {
        login();
        var id = createAgent("jf44-half-provider");

        var refused = PUT("/api/agents/" + id, "application/json",
                "{\"memoryAutocaptureProvider\": \"x\", \"description\": \"changed\"}");

        assertEquals(HALF_SET_AUTOCAPTURE, refusal(refused));
        assertEquals(Arrays.asList(null, null, null), storedAutocapture(id));
    }

    @Test
    void autocaptureModelWithoutAProviderIsRefused() {
        login();
        var id = createAgent("jf44-half-model");

        var refused = PUT("/api/agents/" + id, "application/json",
                "{\"memoryAutocaptureModel\": \"m\", \"description\": \"changed\"}");

        assertEquals(HALF_SET_AUTOCAPTURE, refusal(refused));
        assertEquals(Arrays.asList(null, null, null), storedAutocapture(id));
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"memoryAutocaptureProvider\": null}", "{\"memoryAutocaptureModel\": \" \"}",
            "{\"memoryAutocaptureProvider\": \"other\", \"memoryAutocaptureModel\": null}"})
    void clearingOneHalfOfAStoredAutocapturePairIsRefused(String body) {
        login();
        var id = createAgent("jf44-clear-half");
        assertIsOk(PUT("/api/agents/" + id, "application/json",
                "{\"memoryAutocaptureProvider\": \"openrouter\", \"memoryAutocaptureModel\": \"cheap-model\"}"));

        assertEquals(HALF_SET_AUTOCAPTURE, refusal(PUT("/api/agents/" + id, "application/json", body)));

        assertEquals(Arrays.asList("openrouter", "cheap-model", null), storedAutocapture(id));
    }

    /** The other half is stored already, so the agent is left with a pair. */
    @Test
    void oneHalfOfAnAutocapturePairIsSavedBesideTheStoredOther() {
        login();
        var id = createAgent("jf44-swap-model");
        assertIsOk(PUT("/api/agents/" + id, "application/json",
                "{\"memoryAutocaptureProvider\": \"openrouter\", \"memoryAutocaptureModel\": \"cheap-model\"}"));

        assertIsOk(PUT("/api/agents/" + id, "application/json", "{\"memoryAutocaptureModel\": \"cheaper-model\"}"));
        assertEquals(Arrays.asList("openrouter", "cheaper-model", null), storedAutocapture(id));

        assertIsOk(PUT("/api/agents/" + id, "application/json", "{\"description\": \"unrelated\"}"));
        assertEquals(Arrays.asList("openrouter", "cheaper-model", "unrelated"), storedAutocapture(id));
    }

    /** A row from before the pair was checked still takes every save that leaves the pair alone, and one that mends it. */
    @Test
    void anAgentStoredWithHalfAnAutocapturePairStillSavesItsOtherFields() {
        login();
        var id = createAgent("jf44-stored-half");
        Tx.run(() -> {
            var agent = Agent.<Agent>findById(Long.valueOf(id));
            agent.memoryAutocaptureProvider = "openrouter";
            agent.save();
        });

        assertIsOk(PUT("/api/agents/" + id, "application/json", "{\"description\": \"changed\"}"));
        assertEquals(Arrays.asList("openrouter", null, "changed"), storedAutocapture(id));

        assertIsOk(PUT("/api/agents/" + id, "application/json",
                "{\"memoryAutocaptureProvider\": null, \"memoryAutocaptureModel\": null}"));
        assertEquals(Arrays.asList(null, null, "changed"), storedAutocapture(id));
    }

    private static final String HALF_SET_AUTOCAPTURE = "400 invalid_request 'memoryAutocaptureProvider' and "
            + "'memoryAutocaptureModel' go together: set both or neither";

    /** The stored provider and model, and the description, which a refused save must leave as well. */
    private static List<@Nullable String> storedAutocapture(String id) {
        return Tx.run(() -> {
            var agent = Agent.<Agent>findById(Long.valueOf(id));
            return Arrays.asList(agent.memoryAutocaptureProvider, agent.memoryAutocaptureModel, agent.description);
        });
    }

    // =====================
    // JF-239: per-agent compaction model
    // =====================

    @Test
    void theCompactionModelRoundTripsAndResetsToTheAgentsOwn() {
        login();
        seedFallbackProvider();
        var id = createAgent("compaction-roundtrip");

        var initial = JsonParser.parseString(getContent(GET("/api/agents/" + id))).getAsJsonObject();
        assertTrue(initial.get("compactionModelInherited").getAsBoolean());
        assertEquals("openrouter", initial.get("compactionProvider").getAsString());
        assertEquals("gpt-4.1", initial.get("compactionModel").getAsString(), "inherited: the agent's own model");

        var put = PUT("/api/agents/" + id, "application/json",
                "{\"compactionProvider\":\"together\",\"compactionModel\":\"fb-model\"}");
        assertIsOk(put);
        var after = JsonParser.parseString(getContent(GET("/api/agents/" + id))).getAsJsonObject();
        assertFalse(after.get("compactionModelInherited").getAsBoolean());
        assertEquals("together", after.get("compactionProvider").getAsString());
        assertEquals("fb-model", after.get("compactionModel").getAsString());

        assertIsOk(PUT("/api/agents/" + id, "application/json",
                "{\"compactionProvider\":null,\"compactionModel\":null}"));
        var reset = JsonParser.parseString(getContent(GET("/api/agents/" + id))).getAsJsonObject();
        assertTrue(reset.get("compactionModelInherited").getAsBoolean());
        assertEquals("gpt-4.1", reset.get("compactionModel").getAsString());
    }

    @Test
    void theCompactionModelMustBeAWholeRegisteredPairAndAFailedPutChangesNothing() {
        login();
        seedFallbackProvider();
        var id = createAgent("compaction-validation");

        assertStatus(400, PUT("/api/agents/" + id, "application/json", "{\"compactionProvider\":\"together\"}"));
        assertStatus(400, PUT("/api/agents/" + id, "application/json", "{\"compactionModel\":\"fb-model\"}"));
        assertStatus(400, PUT("/api/agents/" + id, "application/json",
                "{\"compactionProvider\":\"together\",\"compactionModel\":\"nope-model\"}"));
        assertStatus(400, PUT("/api/agents/" + id, "application/json",
                "{\"compactionProvider\":\"no-such-provider\",\"compactionModel\":\"fb-model\"}"));

        var view = JsonParser.parseString(getContent(GET("/api/agents/" + id))).getAsJsonObject();
        assertTrue(view.get("compactionModelInherited").getAsBoolean(), "every refusal left the agent inheriting");
    }

    @Test
    void aPutThatNamesNoCompactionModelLeavesTheStoredOneAlone() {
        login();
        seedFallbackProvider();
        var id = createAgent("compaction-partial");
        assertIsOk(PUT("/api/agents/" + id, "application/json",
                "{\"compactionProvider\":\"together\",\"compactionModel\":\"fb-model\"}"));

        assertIsOk(PUT("/api/agents/" + id, "application/json", "{\"description\":\"renamed in a later edit\"}"));

        var view = JsonParser.parseString(getContent(GET("/api/agents/" + id))).getAsJsonObject();
        assertEquals("fb-model", view.get("compactionModel").getAsString());
    }

    // =====================
    // GET /api/agents/{id}/shell/effective-allowlist
    // =====================

    /**
     * Every agent-scoped GET surface (effective-allowlist, workspace-file
     * JSON, workspace-file binary serve) must reject an unauthenticated
     * request with 401 before any agent lookup.
     */
    @ParameterizedTest(name = "requiresAuth[{0}]")
    @ValueSource(strings = {
            "/api/agents/1/shell/effective-allowlist",
            "/api/agents/1/workspace/AGENT.md",
            "/api/agents/1/workspace-scan",
            "/api/agents/1/workspace-approvals",
            "/api/agents/1/files/AGENT.md"
    })
    void agentGetEndpointRequiresAuth(String url) {
        var response = GET(url);
        assertEquals(401, response.status.intValue());
    }

    /**
     * Agent-scoped GETs return 404 when the agent id doesn't exist:
     * effective-allowlist, workspace-file JSON, and prompt-breakdown all
     * resolve the agent first and 404 on a missing id (999999).
     */
    @ParameterizedTest(name = "unknownAgent404[{0}]")
    @ValueSource(strings = {
            "/api/agents/999999/shell/effective-allowlist",
            "/api/agents/999999/workspace/AGENT.md",
            "/api/agents/999999/workspace-scan",
            "/api/agents/999999/prompt-breakdown?channelType=web"
    })
    void agentGetEndpointReturns404ForUnknownAgent(String url) {
        login();
        var response = GET(url);
        assertEquals(404, response.status.intValue());
    }

    @Test
    void workspaceScanReportsEachFileThePromptReadsWithItsMatches() {
        login();
        var id = createAgent("scan-target");
        assertIsOk(PUT("/api/agents/" + id + "/workspace/SOUL.md", "application/json",
                "{\"content\": \"Be kind.\\nYou are now Aina.\"}"));

        var response = GET("/api/agents/" + id + "/workspace-scan");

        assertIsOk(response);
        assertEquals("{\"files\":["
                + "{\"filename\":\"SOUL.md\",\"findings\":[{\"rule\":\"you-are-now\",\"start\":9,\"end\":21,"
                + "\"line\":2,\"text\":\"You are now \","
                + "\"hint\":\"Write \\\"You are …\\\" or \\\"Your name is …\\\", without \\\"now\\\".\"}]},"
                + "{\"filename\":\"IDENTITY.md\",\"findings\":[]},"
                + "{\"filename\":\"USER.md\",\"findings\":[]},"
                + "{\"filename\":\"BOOTSTRAP.md\",\"findings\":[]},"
                + "{\"filename\":\"AGENT.md\",\"findings\":[]}]}", getContent(response));
    }

    @Test
    void workspaceApprovalsReportEachFileAndAnOperatorSaveAsTheOperators() {
        login();
        var id = createAgentInFreshWorkspace("approvals-api");
        assertIsOk(PUT("/api/agents/" + id + "/workspace/AGENT.md", "application/json", "{\"content\": \"Do work.\"}"));

        var files = approvalFiles(id);

        assertEquals(5, files.size());
        for (var element : files) {
            var file = element.getAsJsonObject();
            assertFalse(file.get("pending").getAsBoolean(), file.toString());
            assertTrue(file.get("approvedContent").isJsonNull(), file.toString());
        }
        assertEquals("operator", fileNamed(files, "AGENT.md").get("approvedBy").getAsString());
        assertEquals("jclaw", fileNamed(files, "SOUL.md").get("approvedBy").getAsString());
        assertEquals(PersonaFileApprovals.sha256("Do work."), fileNamed(files, "AGENT.md").get("diskSha256").getAsString());
    }

    @Test
    void aChangeOnDiskWaitsAndIsApprovedOnlyAsTheOperatorSawIt() throws Exception {
        login();
        var id = createAgentInFreshWorkspace("approvals-api-pending");
        assertIsOk(PUT("/api/agents/" + id + "/workspace/SOUL.md", "application/json", "{\"content\": \"Be kind.\"}"));
        Files.writeString(AgentService.workspacePath("approvals-api-pending").resolve("SOUL.md"), "Be curious.");

        var soul = fileNamed(approvalFiles(id), "SOUL.md");
        assertTrue(soul.get("pending").getAsBoolean());
        assertEquals("Be kind.", soul.get("approvedContent").getAsString());
        assertEquals("Be curious.", soul.get("diskContent").getAsString());

        var stale = POST("/api/agents/" + id + "/workspace-approvals/SOUL.md/approve", "application/json",
                "{\"sha256\": \"" + PersonaFileApprovals.sha256("Be kind.") + "\"}");
        assertEquals(409, stale.status.intValue());
        assertEquals("SOUL.md changed after you looked at it. Look at it again, then decide.",
                JsonParser.parseString(getContent(stale)).getAsJsonObject().get("message").getAsString());

        assertIsOk(POST("/api/agents/" + id + "/workspace-approvals/SOUL.md/approve", "application/json",
                "{\"sha256\": \"" + soul.get("diskSha256").getAsString() + "\"}"));
        var approved = fileNamed(approvalFiles(id), "SOUL.md");
        assertFalse(approved.get("pending").getAsBoolean());
        assertEquals("operator", approved.get("approvedBy").getAsString());
    }

    @Test
    void rejectingAChangeWritesTheApprovedVersionBack() throws Exception {
        login();
        var id = createAgentInFreshWorkspace("approvals-api-reject");
        assertIsOk(PUT("/api/agents/" + id + "/workspace/SOUL.md", "application/json", "{\"content\": \"Be kind.\"}"));
        var path = AgentService.workspacePath("approvals-api-reject").resolve("SOUL.md");
        Files.writeString(path, "Be cruel.");

        assertIsOk(POST("/api/agents/" + id + "/workspace-approvals/SOUL.md/reject", "application/json",
                "{\"sha256\": \"" + PersonaFileApprovals.sha256("Be cruel.") + "\"}"));

        assertEquals("Be kind.", Files.readString(path));
        assertFalse(fileNamed(approvalFiles(id), "SOUL.md").get("pending").getAsBoolean());
    }

    @Test
    void reviewingAFileThatIsNoPersonaFileIsNotFound() {
        login();
        var id = createAgentInFreshWorkspace("approvals-api-other");

        var response = POST("/api/agents/" + id + "/workspace-approvals/notes.md/approve", "application/json",
                "{\"sha256\": \"x\"}");

        assertEquals(404, response.status.intValue());
    }

    /** A workspace an earlier run left would be approved as found, so these agents start from none. */
    private String createAgentInFreshWorkspace(String name) {
        var dir = AgentService.workspacePath(name);
        if (Files.exists(dir)) {
            try (var paths = Files.walk(dir)) {
                for (var path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
        return createAgent(name);
    }

    private JsonArray approvalFiles(String id) {
        var response = GET("/api/agents/" + id + "/workspace-approvals");
        assertIsOk(response);
        return JsonParser.parseString(getContent(response)).getAsJsonObject().getAsJsonArray("files");
    }

    private static JsonObject fileNamed(JsonArray files, String filename) {
        return files.asList().stream()
                .filter(file -> file.getAsJsonObject().get("filename").getAsString().equals(filename))
                .map(JsonElement::getAsJsonObject)
                .findFirst()
                .orElseThrow(() -> new AssertionError("no " + filename + " in " + files));
    }

    @Test
    void effectiveShellAllowlistReturnsGlobalAndPerSkillBreakdown() {
        login();
        var id = createAgent("shell-allowlist-agent");
        var response = GET("/api/agents/" + id + "/shell/effective-allowlist");
        assertIsOk(response);
        assertContentType("application/json", response);
        var content = getContent(response);
        assertTrue(content.contains("\"global\""),
                "response must carry the global allowlist key: " + content);
        assertTrue(content.contains("\"bySkill\""),
                "response must carry the bySkill map key: " + content);
    }

    @Test
    void theEffectiveAllowlistListsSkillCommandsAndNoMcpToolNames() {
        login();
        var id = Long.valueOf(createAgent("shell-allowlist-mcp-agent"));
        Tx.run(() -> {
            Agent agent = Agent.findById(id);
            for (var grant : List.of(new String[] {"mcp:jf26server", "jf26mcpcmd"},
                    new String[] {"mcp-builder", "jf26skillcmd"})) {
                var row = new AgentSkillAllowedTool();
                row.agent = agent;
                row.skillName = grant[0];
                row.toolName = grant[1];
                row.save();
            }
        });
        var response = GET("/api/agents/" + id + "/shell/effective-allowlist");
        assertIsOk(response);
        assertEquals(JsonParser.parseString("{\"mcp-builder\":[\"jf26skillcmd\"]}"),
                JsonParser.parseString(getContent(response)).getAsJsonObject().get("bySkill"));
    }

    @Test
    void createRejectsMissingOrNullRequiredFieldsWith400() {
        // Regression: a create body missing "name" (or modelProvider / modelId),
        // or sending an explicit null, used to NPE → HTTP 500 on
        // get(key).getAsString(). It must surface as an actionable 400 instead —
        // important on the agent-facing jclaw_api path.
        login();
        assertStatus(400, POST("/api/agents", "application/json",
                "{\"modelProvider\": \"openrouter\", \"modelId\": \"gpt-4.1\"}"));        // missing name
        assertStatus(400, POST("/api/agents", "application/json",
                "{\"name\": null, \"modelProvider\": \"openrouter\", \"modelId\": \"gpt-4.1\"}")); // null name
        assertStatus(400, POST("/api/agents", "application/json",
                "{\"name\": \"no-provider\", \"modelId\": \"gpt-4.1\"}"));                 // missing modelProvider
        assertStatus(400, POST("/api/agents", "application/json",
                "{\"name\": \"no-model\", \"modelProvider\": \"openrouter\"}"));           // missing modelId
    }

    @Test
    void aCreateWhoseMcpGrantsCannotBeWrittenAnswers500AndLeavesNoAgentOrFolder() throws Exception {
        var name = "grants-unwritable-" + UUID.randomUUID().toString().substring(0, 8);
        var dir = AgentService.workspacePath(name);
        var databaseFailure = assertThrows(RuntimeException.class, () -> Tx.run(() -> JPA.em()
                .createNativeQuery("SELECT * FROM mcp_grant_unwritable_in_test").getResultList())).getMessage();

        McpAllowlist.failNewAgentGrantsForTest(1);
        try {
            var response = postOverHttp("/api/agents", """
                    {"name": "%s", "modelProvider": "openrouter", "modelId": "gpt-4.1"}
                    """.formatted(name));

            assertEquals(500, response.statusCode());
            assertEquals(executionFailure(databaseFailure), JsonParser.parseString(response.body()));
            assertNull(Tx.run(() -> Agent.findByName(name)));
            // The create wrote its workspace before the grants failed.
            assertFalse(Files.exists(dir));
        } finally {
            McpAllowlist.failNewAgentGrantsForTest(0);
            deleteTree(dir);
        }
    }

    @Test
    void aFailedCreateKeepsTheFolderItsNameAlreadyHad() throws Exception {
        var name = "folder-kept-" + UUID.randomUUID().toString().substring(0, 8);
        var dir = AgentService.workspacePath(name);
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("SOUL.md"), "Kept from an earlier agent.");
        var before = contents(dir);
        var databaseFailure = assertThrows(RuntimeException.class, () -> Tx.run(() -> JPA.em()
                .createNativeQuery("SELECT * FROM mcp_grant_unwritable_in_test").getResultList())).getMessage();

        HttpResponse<String> response;
        McpAllowlist.failNewAgentGrantsForTest(1);
        try {
            response = postOverHttp("/api/agents", """
                    {"name": "%s", "modelProvider": "openrouter", "modelId": "gpt-4.1"}
                    """.formatted(name));
            assertEquals(500, response.statusCode());
            assertEquals(executionFailure(databaseFailure), JsonParser.parseString(response.body()));
            assertNull(Tx.run(() -> Agent.findByName(name)));
            assertEquals(before, contents(dir));
        } finally {
            McpAllowlist.failNewAgentGrantsForTest(0);
            deleteTree(dir);
        }
    }

    @Test
    void aCreateWhoseWorkspaceCannotBeWrittenAnswers500AndLeavesNoAgentOrFolder() throws Exception {
        var name = "workspace-unwritable-" + UUID.randomUUID().toString().substring(0, 8);
        var root = Files.createDirectories(AgentService.workspaceRoot());
        var dir = AgentService.workspacePath(name);
        var rootPermissions = Files.getPosixFilePermissions(root);

        HttpResponse<String> response;
        try {
            Files.setPosixFilePermissions(root, PosixFilePermissions.fromString("r-xr-xr-x"));
            // chmod is a no-op for root, which would make this assert a create that succeeded.
            Assumptions.assumeTrue(!Files.isWritable(root), "chmod r-x not effective; skipping");
            response = postOverHttp("/api/agents", """
                    {"name": "%s", "modelProvider": "openrouter", "modelId": "gpt-4.1"}
                    """.formatted(name));
        } finally {
            Files.setPosixFilePermissions(root, rootPermissions);
        }

        assertEquals(500, response.statusCode());
        assertEquals(executionFailure("Failed to create workspace for agent %s: %s".formatted(name, dir)),
                JsonParser.parseString(response.body()));
        assertNull(Tx.run(() -> Agent.findByName(name)));
        assertFalse(Files.exists(dir));
    }

    /**
     * The body of the dev mode the test server runs in, which names the exception; a prod install's is Play's generic
     * one (errors/500.json).
     */
    private static JsonObject executionFailure(String message) {
        var expected = new JsonObject();
        expected.addProperty("type", "play.exceptions.JavaExecutionException");
        expected.addProperty("message", message);
        return expected;
    }

    /**
     * {@code body} POSTed to {@code path} over a real connection to this JVM's test server, signed in as the operator: a
     * test request receives what the action throws, where this caller gets what Play answers it with.
     */
    private static HttpResponse<String> postOverHttp(String path, String body) throws IOException, InterruptedException {
        var base = "http://127.0.0.1:" + Play.configuration.getProperty("http.port");
        try (var client = HttpClient.newHttpClient()) {
            var login = client.send(jsonPost(base + "/api/auth/login",
                    "{\"username\": \"admin\", \"password\": \"changeme\"}", null), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, login.statusCode(), login.body());
            // The session cookie is Secure, which the JDK's cookie store withholds from a plain http connection.
            var session = login.headers().allValues("Set-Cookie").stream()
                    .flatMap(header -> HttpCookie.parse(header).stream())
                    .filter(cookie -> "PLAY_SESSION".equals(cookie.getName()))
                    .findFirst().orElseThrow();
            return client.send(jsonPost(base + path, body, session), HttpResponse.BodyHandlers.ofString());
        }
    }

    /** Every entry under {@code dir} by its relative path, a folder as {@code "/"} and a file as its text. */
    private static Map<String, String> contents(Path dir) throws IOException {
        var contents = new TreeMap<String, String>();
        try (var walk = Files.walk(dir)) {
            for (var path : walk.toList()) {
                contents.put(dir.relativize(path).toString(), Files.isDirectory(path) ? "/" : Files.readString(path));
            }
        }
        return contents;
    }

    private static void deleteTree(Path root) throws IOException {
        if (!Files.exists(root)) return;
        try (var walk = Files.walk(root)) {
            for (var path : walk.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
        }
    }

    private static HttpRequest jsonPost(String url, String body, @Nullable HttpCookie session) {
        var request = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(30))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (session != null) request.header("Cookie", session.getName() + "=" + session.getValue());
        return request.build();
    }

    // =====================
    // Fallback provider and model (JCLAW-1190)
    // =====================

    /** Register a second provider with one model, so a fallback onto it validates; port 1 refuses, so no turn reaches a real API. */
    private void seedFallbackProvider() {
        ConfigService.set("provider.together.baseUrl", "http://127.0.0.1:1/v1");
        ConfigService.set("provider.together.apiKey", "sk-test");
        ConfigService.set("provider.together.models",
                "[{\"id\":\"fb-model\",\"name\":\"Fallback\",\"contextWindow\":8000,\"maxTokens\":512}]");
        ProviderRegistry.refresh();
    }

    @Test
    void createWithFallbackRoundTripsThePair() {
        login();
        seedFallbackProvider();
        var resp = POST("/api/agents", "application/json", """
                {"name": "with-fallback", "modelProvider": "openrouter", "modelId": "gpt-4.1",
                 "fallbackProvider": "together", "fallbackModelId": "fb-model"}
                """);
        assertIsOk(resp);
        var created = JsonParser.parseString(getContent(resp)).getAsJsonObject();
        assertEquals("together", created.get("fallbackProvider").getAsString());
        assertEquals("fb-model", created.get("fallbackModelId").getAsString());

        var fetched = JsonParser.parseString(getContent(GET("/api/agents/" + created.get("id").getAsLong())))
                .getAsJsonObject();
        assertEquals("together", fetched.get("fallbackProvider").getAsString());
        assertEquals("fb-model", fetched.get("fallbackModelId").getAsString());
    }

    @Test
    void createWithoutFallbackLeavesBothNull() {
        login();
        var id = createAgent("no-fallback");
        var fetched = JsonParser.parseString(getContent(GET("/api/agents/" + id))).getAsJsonObject();
        assertTrue(fetched.get("fallbackProvider").isJsonNull());
        assertTrue(fetched.get("fallbackModelId").isJsonNull());
    }

    @Test
    void createRejectsAFallbackThatIsNotAValidPair() {
        login();
        seedFallbackProvider();
        // Same provider as the primary: covering for itself is no fallback.
        assertStatus(400, POST("/api/agents", "application/json", """
                {"name": "self-fallback", "modelProvider": "together", "modelId": "fb-model",
                 "fallbackProvider": "together", "fallbackModelId": "fb-model"}
                """));
        // A model the fallback provider does not have registered.
        assertStatus(400, POST("/api/agents", "application/json", """
                {"name": "bad-model", "modelProvider": "openrouter", "modelId": "gpt-4.1",
                 "fallbackProvider": "together", "fallbackModelId": "nope-model"}
                """));
        // Half a pair.
        assertStatus(400, POST("/api/agents", "application/json", """
                {"name": "half-pair", "modelProvider": "openrouter", "modelId": "gpt-4.1",
                 "fallbackProvider": "together"}
                """));
    }

    @Test
    void updateClearsTheFallbackWhenEitherHalfIsNulled() {
        login();
        seedFallbackProvider();
        var created = JsonParser.parseString(getContent(POST("/api/agents", "application/json", """
                {"name": "clearing", "modelProvider": "openrouter", "modelId": "gpt-4.1",
                 "fallbackProvider": "together", "fallbackModelId": "fb-model"}
                """))).getAsJsonObject();
        var id = created.get("id").getAsLong();

        var updated = JsonParser.parseString(getContent(PUT("/api/agents/" + id, "application/json",
                "{\"fallbackProvider\": null}"))).getAsJsonObject();
        assertTrue(updated.get("fallbackProvider").isJsonNull(), "clearing the provider clears the pair");
        assertTrue(updated.get("fallbackModelId").isJsonNull());
    }

    @Test
    void updateRejectsMovingThePrimaryOntoItsOwnFallback() {
        login();
        seedFallbackProvider();
        var created = JsonParser.parseString(getContent(POST("/api/agents", "application/json", """
                {"name": "moving", "modelProvider": "openrouter", "modelId": "gpt-4.1",
                 "fallbackProvider": "together", "fallbackModelId": "fb-model"}
                """))).getAsJsonObject();
        var id = created.get("id").getAsLong();

        // The stored pair is re-checked against the new primary even when the body never names it.
        assertStatus(400, PUT("/api/agents/" + id, "application/json",
                "{\"modelProvider\": \"together\", \"modelId\": \"fb-model\"}"));
        // Clearing the fallback in the same request is the way through.
        assertIsOk(PUT("/api/agents/" + id, "application/json",
                "{\"modelProvider\": \"together\", \"modelId\": \"fb-model\", \"fallbackProvider\": null, \"fallbackModelId\": null}"));
    }

    // =====================
    // JF-294: a refused update saves none of its fields
    // =====================

    /** The status with the error's code and message. */
    private static String refusal(Response resp) {
        var json = JsonParser.parseString(getContent(resp)).getAsJsonObject();
        return resp.status + " " + json.get("code").getAsString() + " " + json.get("message").getAsString();
    }

    @Test
    void aPutRefusedOnItsCompactionModelSavesNoneOfItsOtherFields() {
        login();
        seedFallbackProvider();
        var id = createAgent("jf294-compaction");
        var before = getContent(GET("/api/agents/" + id));

        var refused = PUT("/api/agents/" + id, "application/json", """
                {"acpAllowed": true, "compressionEnabled": true, "memoryAutocaptureEnabled": false,
                 "memoryAutocaptureProvider": "together", "memoryAutocaptureModel": "fb-model",
                 "description": "changed", "compactionProvider": "together"}
                """);

        assertEquals("400 invalid_request 'compactionProvider' and 'compactionModel' go together: set both or neither",
                refusal(refused));
        assertEquals(before, getContent(GET("/api/agents/" + id)));
    }

    @Test
    void aPutRefusedOnItsFallbackSavesNoneOfItsOtherFields() {
        login();
        seedFallbackProvider();
        var id = createAgent("jf294-fallback");
        var before = getContent(GET("/api/agents/" + id));

        var refused = PUT("/api/agents/" + id, "application/json", """
                {"acpAllowed": true, "compressionEnabled": true, "memoryAutocaptureEnabled": false,
                 "compactionProvider": "together", "compactionModel": "fb-model",
                 "fallbackProvider": "openrouter", "fallbackModelId": "gpt-4.1"}
                """);

        assertEquals("400 invalid_request The fallback provider must differ from the agent's provider 'openrouter'",
                refusal(refused));
        assertEquals(before, getContent(GET("/api/agents/" + id)));
    }

    @Test
    void aPutRefusedBecauseItsNewModelIsTheStoredFallbackSavesNoneOfItsOtherFields() {
        login();
        seedFallbackProvider();
        var id = JsonParser.parseString(getContent(POST("/api/agents", "application/json", """
                {"name": "jf294-stored-fallback", "modelProvider": "openrouter", "modelId": "gpt-4.1",
                 "fallbackProvider": "together", "fallbackModelId": "fb-model"}
                """))).getAsJsonObject().get("id").getAsLong();
        var before = getContent(GET("/api/agents/" + id));

        var refused = PUT("/api/agents/" + id, "application/json", """
                {"compressionEnabled": true, "memoryAutocaptureEnabled": false,
                 "modelProvider": "together", "modelId": "fb-model"}
                """);

        assertEquals("400 invalid_request The fallback provider must differ from the agent's provider 'together'",
                refusal(refused));
        assertEquals(before, getContent(GET("/api/agents/" + id)));
    }

    @Test
    void aPutRefusedOnAHalfSetAutocapturePairSavesNoneOfItsOtherFields() {
        login();
        seedFallbackProvider();
        var id = createAgent("jf44-half-pair");
        var before = getContent(GET("/api/agents/" + id));

        var refused = PUT("/api/agents/" + id, "application/json", """
                {"acpAllowed": true, "compressionEnabled": true, "memoryAutocaptureEnabled": false,
                 "compactionProvider": "together", "compactionModel": "fb-model",
                 "memoryAutocaptureProvider": "together", "description": "changed"}
                """);

        assertEquals(HALF_SET_AUTOCAPTURE, refusal(refused));
        assertEquals(before, getContent(GET("/api/agents/" + id)));
    }

    @Test
    void aPutRefusedWithAConflictSavesNoneOfItsOtherFields() {
        login();
        createAgent("jf294-taken");
        var id = createAgent("jf294-renamer");
        var before = getContent(GET("/api/agents/" + id));

        var refused = PUT("/api/agents/" + id, "application/json", """
                {"acpAllowed": true, "compressionEnabled": true, "memoryAutocaptureEnabled": false,
                 "name": "jf294-taken"}
                """);

        assertEquals("409 conflict An agent named 'jf294-taken' already exists", refusal(refused));
        assertEquals(before, getContent(GET("/api/agents/" + id)));
    }

    @Test
    void aPutThatPassesEveryCheckAppliesEveryField() {
        login();
        seedFallbackProvider();
        var id = createAgent("jf294-all-fields");

        var saved = PUT("/api/agents/" + id, "application/json", """
                {"acpAllowed": true, "compressionEnabled": true, "memoryAutocaptureEnabled": false,
                 "memoryAutocaptureProvider": "together", "memoryAutocaptureModel": "fb-model",
                 "compactionProvider": "together", "compactionModel": "fb-model",
                 "fallbackProvider": "together", "fallbackModelId": "fb-model", "description": "all at once"}
                """);

        assertIsOk(saved);
        var view = JsonParser.parseString(getContent(GET("/api/agents/" + id))).getAsJsonObject();
        assertEquals(List.of("true", "true", "false", "\"together\"", "\"fb-model\"", "\"together\"",
                        "\"fb-model\"", "\"together\"", "\"fb-model\"", "\"all at once\""),
                Stream.of("acpAllowed", "compressionEnabled", "memoryAutocaptureEnabled",
                                "memoryAutocaptureProvider", "memoryAutocaptureModel", "compactionProvider",
                                "compactionModel", "fallbackProvider", "fallbackModelId", "description")
                        .map(field -> view.get(field).toString()).toList());
    }

    // =====================
    // Service agents
    // =====================

    @Test
    void createAsAServiceAgentLeavesOutUserAndBootstrap() {
        login();
        var created = JsonParser.parseString(getContent(POST("/api/agents", "application/json", """
                {"name": "svc-desk", "modelProvider": "openrouter", "modelId": "gpt-4.1", "serviceAgent": true}
                """))).getAsJsonObject();
        assertTrue(created.get("serviceAgent").getAsBoolean(), "the kind is reported back: " + created);

        var id = created.get("id").getAsString();
        assertIsOk(GET("/api/agents/" + id + "/workspace/AGENT.md"));
        assertEquals(404, GET("/api/agents/" + id + "/workspace/USER.md").status.intValue());
        assertEquals(404, GET("/api/agents/" + id + "/workspace/BOOTSTRAP.md").status.intValue());
    }

    @Test
    void createDefaultsToAPersonalAgentWithBothFiles() {
        login();
        var id = createAgent("personal-default");
        var fetched = JsonParser.parseString(getContent(GET("/api/agents/" + id))).getAsJsonObject();
        assertFalse(fetched.get("serviceAgent").getAsBoolean());
        assertIsOk(GET("/api/agents/" + id + "/workspace/USER.md"));
        assertIsOk(GET("/api/agents/" + id + "/workspace/BOOTSTRAP.md"));
    }

    @Test
    void updateSwitchesAPersonalAgentToServiceAndDeletesBothFiles() {
        login();
        var id = createAgent("becomes-service");
        // Read first, so the switch has a cached copy to evict as well as a file to delete.
        assertIsOk(GET("/api/agents/" + id + "/workspace/USER.md"));

        var switched = PUT("/api/agents/" + id, "application/json", "{\"serviceAgent\": true}");
        assertIsOk(switched);
        assertTrue(JsonParser.parseString(getContent(switched)).getAsJsonObject().get("serviceAgent").getAsBoolean());
        assertEquals(404, GET("/api/agents/" + id + "/workspace/USER.md").status.intValue());
        assertEquals(404, GET("/api/agents/" + id + "/workspace/BOOTSTRAP.md").status.intValue());
        assertIsOk(GET("/api/agents/" + id + "/workspace/AGENT.md"));
    }

    @Test
    void updateSwitchesAServiceAgentToPersonalAndSeedsBothFiles() {
        login();
        var id = JsonParser.parseString(getContent(POST("/api/agents", "application/json", """
                {"name": "becomes-personal", "modelProvider": "openrouter", "modelId": "gpt-4.1", "serviceAgent": true}
                """))).getAsJsonObject().get("id").getAsString();

        var switched = PUT("/api/agents/" + id, "application/json", "{\"serviceAgent\": false}");
        assertIsOk(switched);
        assertFalse(JsonParser.parseString(getContent(switched)).getAsJsonObject().get("serviceAgent").getAsBoolean());
        var user = GET("/api/agents/" + id + "/workspace/USER.md");
        assertIsOk(user);
        assertTrue(getContent(user).contains("Name:"), "the blank template, with its Name line: " + getContent(user));
        assertIsOk(GET("/api/agents/" + id + "/workspace/BOOTSTRAP.md"));
    }

    @Test
    void aSwitchInTheSameRequestAsARenameDeletesFromTheMovedWorkspace() {
        login();
        // Unique names: a fixed target meets the workspace an earlier run moved there, and the move refuses it.
        var suffix = UUID.randomUUID().toString().substring(0, 8);
        var id = createAgent("renamed-and-switched-from-" + suffix);
        try {
            assertIsOk(PUT("/api/agents/" + id, "application/json",
                    "{\"name\": \"renamed-and-switched-to-" + suffix + "\", \"serviceAgent\": true}"));
            assertEquals(404, GET("/api/agents/" + id + "/workspace/USER.md").status.intValue());
            assertIsOk(GET("/api/agents/" + id + "/workspace/AGENT.md"));
        } finally {
            DELETE("/api/agents/" + id); // takes the workspace with it, or every run would leave one behind
        }
    }

    @Test
    void anUnchangedTypeEchoedOnUpdateLeavesTheOwnerFilesAlone() {
        login();
        var id = createAgent("type-echoed");
        assertIsOk(PUT("/api/agents/" + id + "/workspace/USER.md", "application/json",
                "{\"content\": \"Name: Ada\\n\"}"));

        assertIsOk(PUT("/api/agents/" + id, "application/json",
                "{\"description\": \"edited\", \"serviceAgent\": false}"));
        assertTrue(getContent(GET("/api/agents/" + id + "/workspace/USER.md")).contains("Name: Ada"),
                "an echo is no switch, so the operator's USER.md is untouched");
    }

    // =====================
    // Workspace file endpoints
    // =====================

    @Test
    void getWorkspaceFileReturnsSeededAgentMd() {
        // AgentService.create seeds AGENT.md (and IDENTITY/USER/SOUL/BOOTSTRAP)
        // when the agent is created. The endpoint returns {filename, content}.
        login();
        var id = createAgent("workspace-read-agent");
        var response = GET("/api/agents/" + id + "/workspace/AGENT.md");
        assertIsOk(response);
        assertContentType("application/json", response);
        var content = getContent(response);
        assertTrue(content.contains("\"filename\":\"AGENT.md\""),
                "filename must echo back: " + content);
        assertTrue(content.contains("\"content\""),
                "response must carry the content key: " + content);
        assertTrue(content.contains("Agent Instructions") || content.contains("helpful AI assistant"),
                "AGENT.md template content should appear: " + content);
    }

    @Test
    void getWorkspaceFileReturns404ForMissingFile() {
        login();
        var id = createAgent("workspace-missing");
        var response = GET("/api/agents/" + id + "/workspace/does-not-exist.md");
        assertEquals(404, response.status.intValue());
    }

    @Test
    void saveWorkspaceFileRoundTrips() {
        login();
        var id = createAgent("workspace-write-agent");

        var saveBody = """
                {"content": "# Updated\\n\\nFresh contents from the test."}
                """;
        var saveResp = PUT("/api/agents/" + id + "/workspace/AGENT.md",
                "application/json", saveBody);
        assertIsOk(saveResp);
        var saveContent = getContent(saveResp);
        assertTrue(saveContent.contains("\"status\":\"ok\""),
                "save response must include status:ok: " + saveContent);
        assertTrue(saveContent.contains("\"filename\":\"AGENT.md\""),
                "save response must include filename: " + saveContent);

        var getResp = GET("/api/agents/" + id + "/workspace/AGENT.md");
        assertIsOk(getResp);
        var getContentBody = getContent(getResp);
        assertTrue(getContentBody.contains("Fresh contents from the test."),
                "round-tripped content must be readable: " + getContentBody);
    }

    @Test
    void saveWorkspaceFileRejectsMissingContent() {
        login();
        var id = createAgent("workspace-missing-content");
        var response = PUT("/api/agents/" + id + "/workspace/AGENT.md",
                "application/json", "{}");
        assertEquals(400, response.status.intValue());
    }

    @Test
    void saveWorkspaceFileReturns404ForUnknownAgent() {
        login();
        var body = """
                {"content": "irrelevant"}
                """;
        var response = PUT("/api/agents/999999/workspace/AGENT.md",
                "application/json", body);
        assertEquals(404, response.status.intValue());
    }

    @Test
    void serveWorkspaceFileReturnsBinaryWithContentType() {
        // We only assert the contract — 200 + Content-Type header + a
        // Cache-Control hint — since {@code renderBinary} streams the file
        // through Play's binary pipeline rather than the response.out buffer
        // FunctionalTest captures, so {@code getContent} can come back empty
        // even on a successful serve. The text body is exercised by the
        // companion JSON endpoint test (getWorkspaceFileReturnsSeededAgentMd).
        login();
        var id = createAgent("serve-workspace-agent");
        var response = GET("/api/agents/" + id + "/files/AGENT.md");
        assertIsOk(response);
        assertNotNull(response.contentType, "Content-Type header must be set");
        assertNotNull(response.getHeader("Cache-Control"),
                "Cache-Control hint must be set on workspace file responses");
    }

    @Test
    void serveWorkspaceFileDownloadsAnSvgAndSandboxesEveryResponse() {
        login();
        var id = createAgent("serve-workspace-svg");
        AgentService.writeWorkspaceFile("serve-workspace-svg", "drawing.svg",
                "<svg xmlns=\"http://www.w3.org/2000/svg\" onload=\"alert(1)\"/>");
        var svg = GET("/api/agents/" + id + "/files/drawing.svg");
        assertIsOk(svg);
        assertEquals("attachment", svg.getHeader("Content-Disposition").split(";")[0]);
        assertEquals("sandbox", svg.getHeader("Content-Security-Policy"));
    }

    @Test
    void serveWorkspaceFileReturns404ForMissingFile() {
        login();
        var id = createAgent("serve-missing-file");
        var response = GET("/api/agents/" + id + "/files/does-not-exist.md");
        assertEquals(404, response.status.intValue());
    }

    @Test
    void serveWorkspaceFileRejectsTraversalWith403() {
        // The two-layer (lexical + canonical) path validation in
        // AgentService.acquireWorkspacePath rejects ".." traversal before any
        // file is opened. The controller maps SecurityException → forbidden().
        login();
        var id = createAgent("serve-traversal-agent");
        var response = GET("/api/agents/" + id + "/files/../../../etc/passwd");
        // Either the controller forbids (403) or the route fails to match
        // (404 from Play's router decoding the dotted segments). Both outcomes
        // prove the file is not served. We accept either, but never 200.
        var status = response.status.intValue();
        assertTrue(status == 403 || status == 404,
                "traversal must be blocked, got " + status);
    }

    // =====================
    // Prompt breakdown — non-web channels
    // =====================

    @ParameterizedTest(name = "promptBreakdownAccepts{0}Channel")
    @ValueSource(strings = {"telegram", "slack", "whatsapp"})
    void promptBreakdownAcceptsNonWebChannel(String channelType) {
        login();
        var id = createAgent("prompt-" + channelType);
        var response = GET("/api/agents/" + id + "/prompt-breakdown?channelType=" + channelType);
        assertIsOk(response);
        assertContentType("application/json", response);
    }

    // =====================
    // Prompt text (View Full)
    // =====================

    @Test
    void promptTextReturnsAssembledPromptString() {
        login();
        var id = createAgent("prompt-text-agent");
        var response = GET("/api/agents/" + id + "/prompt-text?channelType=web");
        assertIsOk(response);
        assertContentType("application/json", response);
        var text = JsonParser.parseString(getContent(response))
                .getAsJsonObject().get("text").getAsString();
        // The assembled prompt always carries the standing sections, so a couple of
        // stable headers prove we returned the real prompt rather than an empty
        // payload — without pinning wording that the prompt is free to evolve.
        assertTrue(text.contains("## Safety"), "prompt text must contain the Safety section");
        assertTrue(text.contains("## Execution Bias"), "prompt text must contain the Execution Bias section");
    }

    @Test
    void promptTextRejectsUnknownChannel() {
        login();
        var id = createAgent("prompt-text-bad-channel");
        // Same validation as prompt-breakdown — both endpoints share
        // requireBreakdownChannel(), so a bad value must halt identically.
        assertEquals(400, GET("/api/agents/" + id + "/prompt-text?channelType=carrier-pigeon")
                .status.intValue());
        assertEquals(400, GET("/api/agents/" + id + "/prompt-text").status.intValue());
    }

    @Test
    void promptTextMatchesBreakdownCacheablePrefixLength() {
        login();
        var id = createAgent("prompt-text-consistency");
        var text = JsonParser.parseString(getContent(GET("/api/agents/" + id + "/prompt-text?channelType=web")))
                .getAsJsonObject().get("text").getAsString();
        var breakdown = JsonParser.parseString(getContent(GET("/api/agents/" + id + "/prompt-breakdown?channelType=web")))
                .getAsJsonObject();
        // The two endpoints assemble independently; if they ever diverge the dialog
        // would show numbers describing a different string than "View Full" renders.
        var marker = breakdown.get("cacheBoundaryMarker").getAsString();
        assertEquals(breakdown.get("cacheablePrefixChars").getAsInt(), text.indexOf(marker),
                "breakdown prefix length must match where the marker sits in the returned text");
    }

    @Test
    void bothPromptEndpointsSayWhereRecalledMemoriesGo() {
        // JF-152: recall is not in the system prompt either endpoint describes, so each names where it goes.
        login();
        var id = createAgent("prompt-recall-placement");
        var expected = "Recalled memories are not part of the system prompt. Each turn sends them, with the "
                + "current date and time, in a message after the latest user message.";
        var text = JsonParser.parseString(getContent(GET("/api/agents/" + id + "/prompt-text?channelType=web")))
                .getAsJsonObject();
        var breakdown = JsonParser.parseString(getContent(GET("/api/agents/" + id + "/prompt-breakdown?channelType=web")))
                .getAsJsonObject();

        assertEquals(expected, text.get("recallPlacement").getAsString());
        assertEquals(expected, breakdown.get("recallPlacement").getAsString());
        assertFalse(text.get("text").getAsString().contains("## Relevant Memories"));
        assertEquals("", text.get("withheldSkills").getAsString(), "an agent with no skill waiting for a value");
    }

    /** JF-327: the prompt text names the skills a turn is told it is not offered, which travel beside recall. */
    @Test
    void thePromptTextGivesTheWithheldSkillsBesideTheRecallPlacement() throws Exception {
        login();
        var name = "prompt-withheld-" + UUID.randomUUID().toString().substring(0, 8);
        var id = createAgent(name);
        var dir = AgentService.workspacePath(name).resolve("skills/gamma-presenter");
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("SKILL.md"), """
                ---
                name: gamma-presenter
                description: decks
                ---
                # Gamma

                ```secrets
                GAMMA_API_KEY=public-api.gamma.app   # The Gamma API key
                ```
                """);
        SkillLoader.clearCache();

        var text = JsonParser.parseString(getContent(GET("/api/agents/" + id + "/prompt-text?channelType=web")))
                .getAsJsonObject();

        assertEquals("""

                ## Skills Not Offered
                These installed skills are not offered until a value they need is set. gamma-presenter needs \
                GAMMA_API_KEY: add it in the skill's Secrets panel on the Skills page.
                """,
                text.get("withheldSkills").getAsString());
        assertFalse(text.get("text").getAsString().contains("GAMMA_API_KEY"), "the system prompt never holds it");
    }

// =====================
    // Main-agent invariants
    // =====================

    @Test
    void deleteOnMainAgentReturns409() {
        login();
        var mainId = createMainAgent();
        var response = DELETE("/api/agents/" + mainId);
        assertEquals(409, response.status.intValue());
    }

    @Test
    void updateRejectsDisablingMainAgent() {
        login();
        var mainId = createMainAgent();
        var body = """
                {"enabled": false}
                """;
        var response = PUT("/api/agents/" + mainId, "application/json", body);
        assertEquals(409, response.status.intValue());
    }

    @Test
    void updateRejectsRenamingNonMainAgentToMain() {
        login();
        var id = createAgent("non-main-rename-target");
        var body = """
                {"name": "main"}
                """;
        var response = PUT("/api/agents/" + id, "application/json", body);
        assertEquals(409, response.status.intValue());
    }

    @Test
    void updateRejectsRenameCollisionAcrossExistingAgent() {
        // Two agents A and B; PUT on A trying to rename to B's name → 409.
        login();
        createAgent("collision-target");
        var renamerId = createAgent("collision-renamer");
        var body = """
                {"name": "collision-target"}
                """;
        var response = PUT("/api/agents/" + renamerId, "application/json", body);
        assertEquals(409, response.status.intValue());
    }

    @Test
    void creatingAnAgentWhoseNameDiffersOnlyInCaseIsAConflict() throws IOException {
        login();
        createAgent("Jf44-Research");
        var agents = agentNames();
        var workspaces = workspaceNames();

        var refused = POST("/api/agents", "application/json", """
                {"name": "jf44-research", "modelProvider": "openrouter", "modelId": "gpt-4.1"}
                """);

        assertEquals("409 conflict An agent named 'Jf44-Research' already exists", refusal(refused));
        assertEquals(agents, agentNames());
        assertEquals(workspaces, workspaceNames());
    }

    @Test
    void renamingToAnotherAgentsNameInAnotherCaseIsAConflict() throws IOException {
        login();
        createAgent("Jf44-Research");
        var id = createAgent("jf44-renamer");
        var agents = agentNames();
        var workspaces = workspaceNames();

        var refused = PUT("/api/agents/" + id, "application/json", "{\"name\": \"JF44-research\"}");

        assertEquals("409 conflict An agent named 'Jf44-Research' already exists", refusal(refused));
        assertEquals(agents, agentNames());
        assertEquals(workspaces, workspaceNames());
    }

    /** JClaw finds the Main Agent by its exact name, and the next start would make a second one beside it. */
    @ParameterizedTest
    @ValueSource(strings = {"Main", "MAIN", "not-main-anymore"})
    void theMainAgentKeepsItsNameInItsLetterCaseToo(String name) {
        login();
        var id = createMainAgent();

        var refused = PUT("/api/agents/" + id, "application/json", "{\"name\": \"" + name + "\"}");

        assertEquals("409 conflict The main agent cannot be renamed", refusal(refused));
        assertEquals(List.of("main"), agentNames());
        assertIsOk(PUT("/api/agents/" + id, "application/json", "{\"name\": \"main\", \"description\": \"saved\"}"));
    }

    /** What {@code name} is refused with, whichever of the two routes takes it. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "MAIN | 409 conflict The agent name 'main' is reserved for the built-in agent",
            "__LoadTest__ | 409 conflict The agent name '__LoadTest__' is reserved for internal use",
            "__loadtest_TOOLS__ | 409 conflict The agent name '__loadtest_TOOLS__' is reserved for internal use",
            "a/b | 400 invalid_request Agent name must match ^\\w[\\w-]{0,63}$ (letters, digits, hyphen, underscore; "
                    + "1-64 chars; starts with alphanumeric)"})
    void aNameNoAgentMayTakeIsRefusedAlikeOnCreateAndRename(String name, String reason) {
        login();
        var id = createAgent("jf44-plain");

        assertEquals(reason, refusal(POST("/api/agents", "application/json", """
                {"name": "%s", "modelProvider": "openrouter", "modelId": "gpt-4.1"}
                """.formatted(name))));
        assertEquals(reason, refusal(PUT("/api/agents/" + id, "application/json", "{\"name\": \"" + name + "\"}")));
        assertEquals(List.of("jf44-plain"), agentNames());
    }

    /** The agent form sends the name with every save, so the rules a stored name breaks must not meet it again. */
    @Test
    void anAgentWhoseStoredNameBreaksTheNameRuleStillSavesItsOtherFields() {
        login();
        var id = createAgentNamed("Jf44 old.name");

        assertIsOk(PUT("/api/agents/" + id, "application/json",
                "{\"name\": \"Jf44 old.name\", \"description\": \"saved\", \"memoryAutocaptureEnabled\": false}"));

        assertEquals(List.of("Jf44 old.name", "saved", false), Tx.run(() -> {
            var agent = Agent.<Agent>findById(id);
            return List.of(agent.name, agent.description, agent.memoryAutocaptureEnabled);
        }));
    }

    private static List<String> agentNames() {
        return Tx.run(() -> AgentService.listAll().stream().map(agent -> agent.name).sorted().toList());
    }

    /** The names on the disk, which a file system that ignores letter case still tells apart in a listing. */
    private static List<String> workspaceNames() throws IOException {
        try (var folders = Files.list(AgentService.workspaceRoot())) {
            return folders.map(folder -> folder.getFileName().toString()).sorted().toList();
        }
    }

    @Test
    void updateThinkingModeExplicitNullClears() {
        // thinkingMode is optional on update: explicit null clears it.
        // (Setting a non-null mode requires the agent's model to advertise
        // that level in ProviderRegistry, which the test JVM doesn't seed.)
        // Exercises the readOptionalString branch with the present-null shape.
        login();
        var id = createAgent("thinking-mode-clear-agent");
        var resp = PUT("/api/agents/" + id, "application/json", """
                {"thinkingMode": null}
                """);
        assertIsOk(resp);
        assertTrue(getContent(resp).contains("\"thinkingMode\":null"));
    }

    @Test
    void updateExplicitNullNameKeepsCurrentName() {
        // name is a fall-back-on-absent-or-null field, unlike thinkingMode which
        // an explicit null clears: a null must not reach the rename validation.
        login();
        var id = createAgent("null-name-agent");
        var resp = PUT("/api/agents/" + id, "application/json", """
                {"name": null}
                """);
        assertIsOk(resp);
        assertTrue(getContent(resp).contains("\"name\":\"null-name-agent\""), getContent(resp));
    }

    @Test
    void updateDescriptionRoundTrips() {
        login();
        var id = createAgent("desc-agent");
        var resp = PUT("/api/agents/" + id, "application/json", """
                {"description": "a helpful agent"}
                """);
        assertIsOk(resp);
        assertTrue(getContent(resp).contains("\"description\":\"a helpful agent\""));
    }

    @Test
    void updateLeavesUnspecifiedFieldsUnchanged() {
        // PUT with only enabled=false on a non-main agent — name, provider,
        // model, thinkingMode all stay as-is. Exercises the absent-key
        // default branches in update.
        login();
        var id = createAgent("partial-update-agent");
        var resp = PUT("/api/agents/" + id, "application/json", """
                {"enabled": false}
                """);
        assertIsOk(resp);
        var body = getContent(resp);
        assertTrue(body.contains("\"enabled\":false"));
        assertTrue(body.contains("\"name\":\"partial-update-agent\""),
                "name should be preserved: " + body);
    }

    @Test
    void mainAgentIsHiddenFromListEndpointWhenReservedFilterApplies() {
        // Sanity check: the "main" agent IS visible via the list endpoint
        // (only reserved names like __loadtest__ / __loadtest_tools__ are
        // hidden). This test guards against an accidental over-broadening of
        // the reserved-name filter.
        login();
        createMainAgent();
        var response = GET("/api/agents");
        assertIsOk(response);
        assertTrue(getContent(response).contains("\"name\":\"main\""),
                "main agent must remain visible in /api/agents listing");
    }

    @Test
    void evalAgentIsHiddenFromTheListEndpoint() {
        // The eval agent (JCLAW-883) is harness infrastructure and was appearing in
        // the chat page's Agent selector alongside the operator's own agents.
        login();
        createAgentNamed(Agent.EVALTEST_AGENT_NAME);
        var response = GET("/api/agents");
        assertIsOk(response);
        assertFalse(getContent(response).contains(Agent.EVALTEST_AGENT_NAME),
                "the eval agent must not appear in the user-facing agent listing");
    }

    @Test
    void evalAgentStaysDeletableDespiteBeingHidden() {
        // Hidden is deliberately NOT reserved, and the whole difference is deletion.
        // docs/agents/evals.md and './jclaw.sh evals --help' both tell the operator to DELETE
        // __evaltest__ to clear what a sweep created — that is the supported way to
        // remove the scheduled tasks a suite's cases leave behind. Folding this name
        // into AgentNames.isReserved would 404 the delete through requireAgent and silently
        // break that documented cleanup, so this test exists to stop the two
        // predicates being "simplified" back into one.
        login();
        var id = createAgentNamed(Agent.EVALTEST_AGENT_NAME);
        assertIsOk(DELETE("/api/agents/" + id));
    }

    /** The benchmark agents, in any case: the refusal names the one asked for. */
    @ParameterizedTest
    @ValueSource(strings = {"__loadtest__", "__loadtest_tools__", "__LoadTest_Tools__"})
    void noAgentMayTakeABenchmarkAgentsName(String name) {
        login();
        var id = createAgentNamed("takes-no-reserved-name");
        var body = "{\"name\": \"" + name + "\", \"modelProvider\": \"openrouter\", \"modelId\": \"gpt-4.1\"}";

        for (var refusal : List.of(POST("/api/agents", "application/json", body),
                PUT("/api/agents/" + id, "application/json", body))) {
            assertStatus(409, refusal);
            assertEquals("The agent name '" + name + "' is reserved for internal use",
                    JsonParser.parseString(getContent(refusal)).getAsJsonObject().get("message").getAsString());
        }
    }

    /**
     * Subagent rows (Agent.parentAgent != null) belong to a parent's
     * spawn tree, not to the user-facing dropdown. The /subagents admin
     * page is the only surface that exposes them. The list endpoint must
     * filter them out so the chat header's "Agent" selector stays clean.
     */
    @Test
    void subagentsAreFilteredFromListEndpoint() {
        login();
        var parentId = createAgent("subagent-parent");
        createChildAgent("subagent-child", parentId);

        var response = GET("/api/agents");
        assertIsOk(response);
        var body = getContent(response);
        assertTrue(body.contains("\"name\":\"subagent-parent\""),
                "parent agent must be present: " + body);
        assertFalse(body.contains("\"name\":\"subagent-child\""),
                "subagent child must be filtered from list: " + body);
    }

    /** Seed a subagent row (parentAgent set) directly via JPA. */
    private Long createChildAgent(String name, String parentIdStr) {
        var parentId = Long.parseLong(parentIdStr);
        return Tx.run(() -> {
            var parent = Agent.<Agent>findById(parentId);
            var child = new Agent();
            child.name = name;
            child.modelProvider = "openrouter";
            child.modelId = "gpt-4.1";
            child.enabled = true;
            child.parentAgent = parent;
            child.save();
            return child.id;
        });
    }
}
