import com.github.kagkarlsson.scheduler.task.TaskInstanceId;
import com.google.gson.JsonParser;
import models.Agent;
import models.Task;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import play.mvc.Http.Cookie;
import play.mvc.Http.Request;
import play.mvc.Http.Response;
import play.test.Fixtures;
import play.test.FunctionalTest;
import services.EventLogger;
import services.TaskSchedulingServiceTestHooks;
import services.TaskSteps;
import services.Tx;
import tools.TaskTool;

import java.io.ByteArrayInputStream;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Functional HTTP tests for {@code PATCH /api/tasks/{id}} (JCLAW-294).
 * Mirrors the create-endpoint test's shape: AuthFixture +
 * login, agent seed via POST /api/agents, task seed via POST /api/tasks,
 * then exercise PATCH with each patchable field plus the validation /
 * audit cases.
 */
class ApiTasksControllerUpdateTest extends FunctionalTest {

    private static final String AGENT_NAME = "task-update-agent";

    @BeforeEach
    void setup() {
        Fixtures.deleteDatabase();
        AuthFixture.seedAdminPassword("changeme");
        login();
    }

    @AfterEach
    void teardown() {
        EventLogger.flush();
    }

    private void login() {
        var resp = POST("/api/auth/login", "application/json", """
                {"username": "admin", "password": "changeme"}
                """);
        assertIsOk(resp);
    }

    private Long seedAgent() {
        var resp = POST("/api/agents", "application/json", """
                {"name": "%s", "modelProvider": "openrouter", "modelId": "gpt-4.1"}
                """.formatted(AGENT_NAME));
        assertIsOk(resp);
        return Long.parseLong(extractId(getContent(resp)));
    }

    private Long seedTask(Long agentId, String name, String schedule) {
        var resp = POST("/api/tasks", "application/json", """
                {"agentId": %d, "name": "%s", "schedule": "%s"}
                """.formatted(agentId, name, schedule));
        assertIsOk(resp);
        return Long.parseLong(extractId(getContent(resp)));
    }

    private static String extractId(String json) {
        var m = Pattern.compile("\"id\":(\\d+)").matcher(json);
        if (!m.find()) throw new AssertionError("no id in: " + json);
        return m.group(1);
    }

    /**
     * Play 1.x FunctionalTest ships GET / POST / PUT / DELETE helpers
     * but no PATCH. Mirror the PUT implementation locally — same shape,
     * different verb. {@code FunctionalTest.savedCookies} is private
     * static so we reflect to pull it in.
     */
    @SuppressWarnings("unchecked")
    private static Response PATCH(Object url, String contentType, String body) {
        Request request = newRequest();
        String turl = url.toString();
        int q = turl.indexOf('?');
        String path = (q >= 0) ? turl.substring(0, q) : turl;
        String qs = (q >= 0) ? turl.substring(q + 1) : "";
        request.method = "PATCH";
        request.contentType = contentType;
        request.url = turl;
        request.path = path;
        request.querystring = qs;
        request.body = new ByteArrayInputStream(body.getBytes());
        try {
            var f = FunctionalTest.class.getDeclaredField("savedCookies");
            f.setAccessible(true);
            var sc = (Map<String, Cookie>) f.get(null);
            if (sc != null) request.cookies = sc;
        } catch (ReflectiveOperationException e) {
            throw new RuntimeException("Could not read FunctionalTest.savedCookies", e);
        }
        return makeRequest(request);
    }

    // --- Happy paths ---

    @Test
    void updateDescriptionOnly() {
        var agent = seedAgent();
        var taskId = seedTask(agent, "t", "now");

        var resp = PATCH("/api/tasks/" + taskId, "application/json", """
                {"description": "new body"}
                """);
        assertIsOk(resp);
        assertContentMatch("\"description\":\"new body\"", resp);
        // Schedule fields untouched.
        assertContentMatch("\"type\":\"IMMEDIATE\"", resp);
        assertContentMatch("\"scheduleDisplay\":\"now\"", resp);
    }

    @Test
    void updateDescriptionAsAListStoresTheSteps() {
        var agent = seedAgent();
        var taskId = seedTask(agent, "steps", "now");

        var resp = PATCH("/api/tasks/" + taskId, "application/json", """
                {"description": ["Fetch the orders", "Post a summary"]}
                """);
        assertIsOk(resp);
        var stored = JsonParser.parseString(getContent(resp)).getAsJsonObject().get("description").getAsString();
        assertEquals(List.of("Fetch the orders", "Post a summary"), TaskSteps.parse(stored));
    }

    @Test
    void updateScheduleSwitchesType() {
        var agent = seedAgent();
        // Seed as INTERVAL, then switch to CRON.
        var taskId = seedTask(agent, "switcher", "every 1h");

        var resp = PATCH("/api/tasks/" + taskId, "application/json", """
                {"schedule": "@daily"}
                """);
        assertIsOk(resp);
        var body = getContent(resp);
        assertContentMatch("\"type\":\"CRON\"", resp);
        assertContentMatch("\"cronExpression\":\"@daily\"", resp);
        assertContentMatch("\"scheduleDisplay\":\"@daily\"", resp);
        // Cleared intervalSeconds (was 3600 from seed).
        assertTrue(body.contains("\"intervalSeconds\":null"),
                "intervalSeconds should be cleared on type switch; got: " + body);
    }

    // --- A new schedule type and the status (JF-50) ---

    @Test
    void patchingAnActiveCronTaskToAOneShotMakesItPending() {
        assertBothDoorsSettleTheStatus("@daily", Task.Status.ACTIVE, "2h", Task.Type.SCHEDULED, Task.Status.PENDING);
    }

    @Test
    void patchingAPendingOneShotToCronMakesItActive() {
        assertBothDoorsSettleTheStatus("2h", Task.Status.PENDING, "@daily", Task.Type.CRON, Task.Status.ACTIVE);
    }

    /** Patches one task over the API and a twin through task_manager, and expects the same status of each. */
    private void assertBothDoorsSettleTheStatus(String from, Task.Status before, String to, Task.Type type,
                                                Task.Status after) {
        var agent = seedAgent();
        var patched = seedTask(agent, "over-the-api", from);
        var updated = seedTask(agent, "through-the-tool", from);
        assertEquals(List.of(before, before), List.of(stored(patched).status, stored(updated).status));

        var resp = PATCH("/api/tasks/" + patched, "application/json", """
                {"schedule": "%s"}
                """.formatted(to));
        var reply = new TaskTool().execute("""
                {"action":"updateTask","name":"through-the-tool","schedule":"%s"}""".formatted(to), agentRow(agent));

        assertIsOk(resp);
        assertEquals("Task 'through-the-tool' updated.", reply);
        var answered = JsonParser.parseString(getContent(resp)).getAsJsonObject();
        assertEquals(List.of(type.name(), after.name()),
                List.of(answered.get("type").getAsString(), answered.get("status").getAsString()));
        assertEquals(List.of(type, after), List.of(stored(patched).type, stored(patched).status));
        assertEquals(List.of(type, after), List.of(stored(updated).type, stored(updated).status));
    }

    @ParameterizedTest
    @EnumSource(value = Task.Status.class, names = {"PENDING", "ACTIVE"}, mode = EnumSource.Mode.EXCLUDE)
    void aNewScheduleTypeLeavesTheStatusOfATaskThatIsNotWaiting(Task.Status status) {
        var stub = new TaskToolTest.RecordingSchedulerStub();
        var taskId = seedTask(seedAgent(), "not-waiting", "2h");
        setStatus(taskId, status);
        TaskSchedulingServiceTestHooks.setSchedulerClient(stub.proxy());
        try {
            var resp = PATCH("/api/tasks/" + taskId, "application/json", """
                    {"schedule": "@daily"}
                    """);

            assertIsOk(resp);
            assertEquals(status.name(),
                    JsonParser.parseString(getContent(resp)).getAsJsonObject().get("status").getAsString());
            assertEquals(List.of(Task.Type.CRON, status), List.of(stored(taskId).type, stored(taskId).status));
            assertEquals(List.of(taskId.toString()), stub.cancels.stream().map(TaskInstanceId::getId).toList());
            // A running or lost task still holds its row, so this arm finds it there; an ended one is not armed again.
            var ended = status != Task.Status.RUNNING && status != Task.Status.LOST;
            assertEquals(ended ? List.of() : List.of(taskId.toString()),
                    stub.schedules.stream().map(call -> call.instance().getId()).toList());
        } finally {
            TaskSchedulingServiceTestHooks.reset();
        }
    }

    private static Task stored(Long taskId) {
        return Tx.run(() -> Task.<Task>findById(taskId));
    }

    private static Agent agentRow(Long agentId) {
        return Tx.run(() -> Agent.<Agent>findById(agentId));
    }

    private static void setStatus(Long taskId, Task.Status status) {
        Tx.run(() -> {
            Task task = Task.findById(taskId);
            task.status = status;
            task.save();
        });
    }

    // --- enabledToolNames, whichever door stores it (JF-50) ---

    @ParameterizedTest
    @CsvSource(delimiter = '|', nullValues = "null", value = {
            "[\"web_search\",\"exec\"] | [\"web_search\",\"exec\"]",
            "[\"web_search\"] | [\"web_search\"]",
            "[] | null",
            "null | null"})
    void taskManagerStoresAToolListAsTheApiDoes(String sent, String expected) {
        var agentId = seedAgent();
        var agent = agentRow(agentId);
        var list = Objects.requireNonNullElse(sent, "null");
        var posted = POST("/api/tasks", "application/json", """
                {"agentId": %d, "name": "posted", "schedule": "2h", "enabledToolNames": %s}
                """.formatted(agentId, list));
        assertIsOk(posted);
        var patched = seedTask(agentId, "patched", "2h");
        assertIsOk(PATCH("/api/tasks/" + patched, "application/json", """
                {"enabledToolNames": %s}
                """.formatted(list)));
        var createdName = "created";
        new TaskTool().execute("""
                {"action":"createTask","name":"%s","schedule":"2h","enabledToolNames":%s}"""
                .formatted(createdName, list), agent);
        var updated = seedTask(agentId, "updated", "2h");
        assertEquals("Task 'updated' updated.", new TaskTool().execute("""
                {"action":"updateTask","name":"updated","enabledToolNames":%s}""".formatted(list), agent));

        assertEquals(Arrays.asList(expected, expected, expected, expected),
                Arrays.asList(stored(Long.valueOf(extractId(getContent(posted)))).enabledToolNames,
                        stored(patched).enabledToolNames, storedByName(createdName).enabledToolNames,
                        stored(updated).enabledToolNames));
    }

    private static Task storedByName(String name) {
        return Tx.run(() -> Task.find("name = ?1", name).<Task>first());
    }

    @Test
    void updatePausedFlipsTheField() {
        var agent = seedAgent();
        var taskId = seedTask(agent, "p", "every 1h");

        var resp = PATCH("/api/tasks/" + taskId, "application/json", """
                {"paused": true}
                """);
        assertIsOk(resp);
        assertContentMatch("\"paused\":true", resp);
    }

    // --- Unpausing by a patch (JF-53) ---

    /** A one-shot due far ahead, paused as JClaw pauses one, in {@code status}. */
    private Long seedPausedOneShot(Task.Status status) {
        var taskId = seedTask(seedAgent(), "paused-one-shot", "2035-03-14T09:30Z");
        Tx.run(() -> {
            Task task = Task.findById(taskId);
            task.status = status;
            task.paused = true;
            task.failedOccurrences = 3;
            task.pauseReason = "Paused after 3 scheduled runs in a row failed.";
            task.save();
        });
        return taskId;
    }

    private static String pauseState(Long taskId) {
        var task = stored(taskId);
        return task.paused + ":" + task.failedOccurrences + ":" + task.pauseReason;
    }

    @Test
    void unpausingAOneShotWhoseRowWasDroppedRearmsIt() {
        var taskId = seedPausedOneShot(Task.Status.PENDING);
        var stub = new TaskToolTest.RecordingSchedulerStub();
        TaskSchedulingServiceTestHooks.setSchedulerClient(stub.proxy());
        try {
            var resp = PATCH("/api/tasks/" + taskId, "application/json", """
                    {"paused": false}
                    """);

            assertIsOk(resp);
            assertEquals(List.of(taskId + " at 2035-03-14T09:30:00Z"),
                    stub.schedules.stream().map(call -> call.instance().getId() + " at " + call.when()).toList());
            assertEquals(List.of(), stub.cancels);
            var answered = JsonParser.parseString(getContent(resp)).getAsJsonObject();
            assertFalse(answered.get("paused").getAsBoolean());
            assertTrue(answered.get("pauseReason").isJsonNull(), answered::toString);
            assertEquals("false:0:null", pauseState(taskId));
        } finally {
            TaskSchedulingServiceTestHooks.reset();
        }
    }

    @ParameterizedTest
    @EnumSource(value = Task.Status.class, names = {"COMPLETED", "FAILED", "CANCELLED"})
    void unpausingAOneShotThatHasEndedArmsNothing(Task.Status ended) {
        var taskId = seedPausedOneShot(ended);
        var stub = new TaskToolTest.RecordingSchedulerStub();
        TaskSchedulingServiceTestHooks.setSchedulerClient(stub.proxy());
        try {
            assertIsOk(PATCH("/api/tasks/" + taskId, "application/json", """
                    {"paused": false}
                    """));

            assertEquals("false:0:null", pauseState(taskId));
            assertEquals(ended, stored(taskId).status);
            assertEquals(List.of(), stub.schedules);
        } finally {
            TaskSchedulingServiceTestHooks.reset();
        }
    }

    @Test
    void pausedFalseSentToATaskThatIsNotPausedKeepsItsCountOfFailedRuns() {
        var taskId = seedTask(seedAgent(), "failing", "every 1h");
        Tx.run(() -> {
            Task task = Task.findById(taskId);
            task.failedOccurrences = 2;
            task.save();
        });

        assertIsOk(PATCH("/api/tasks/" + taskId, "application/json", """
                {"paused": false}
                """));

        assertEquals("false:2:null", pauseState(taskId));
    }

    @Test
    void updatePlumbingFieldsRoundTrip() {
        var agent = seedAgent();
        var taskId = seedTask(agent, "plumb", "now");

        var resp = PATCH("/api/tasks/" + taskId, "application/json", """
                {"delivery": "slack:#ops", "payloadType": "markdown",
                 "modelProvider": "openrouter", "modelId": "claude-haiku-4-5"}
                """);
        assertIsOk(resp);
        assertContentMatch("\"delivery\":\"slack:#ops\"", resp);
        assertContentMatch("\"payloadType\":\"markdown\"", resp);
        assertContentMatch("\"modelProvider\":\"openrouter\"", resp);
        assertContentMatch("\"modelId\":\"claude-haiku-4-5\"", resp);
    }

    @Test
    void explicitNullClearsField() {
        var agent = seedAgent();
        var taskId = seedTask(agent, "cleartest", "every 1h");

        assertIsOk(PATCH("/api/tasks/" + taskId, "application/json", """
                {"delivery": "telegram:1"}
                """));

        var resp = PATCH("/api/tasks/" + taskId, "application/json", """
                {"delivery": null}
                """);
        assertIsOk(resp);
        var body = getContent(resp);
        assertTrue(body.contains("\"delivery\":null"),
                "delivery should clear to null; got: " + body);
    }

    // --- 400 / 404 paths ---

    @Test
    void rejectsNonexistentTask() {
        var resp = PATCH("/api/tasks/999999", "application/json", """
                {"description": "irrelevant"}
                """);
        assertStatus(404, resp);
    }

    @Test
    void rejectsInvalidSchedule() {
        var agent = seedAgent();
        var taskId = seedTask(agent, "t", "now");

        // Unix 5-field cron should surface the prepend-0 hint
        var resp = PATCH("/api/tasks/" + taskId, "application/json", """
                {"schedule": "0 9 \\u002A \\u002A \\u002A"}
                """);
        assertStatus(400, resp);
        assertTrue(getContent(resp).contains("5 fields"),
                "400 body should call out 5-field count");
    }

    @Test
    void rejectsEmptyBody() {
        var agent = seedAgent();
        var taskId = seedTask(agent, "t", "now");

        var resp = PATCH("/api/tasks/" + taskId, "application/json", "{}");
        assertStatus(400, resp);
    }

    @Test
    void rejectsUnrecognizedOnlyBody() {
        var agent = seedAgent();
        var taskId = seedTask(agent, "t", "now");

        // Body has fields but none are patchable.
        var resp = PATCH("/api/tasks/" + taskId, "application/json", """
                {"unknownField": "value", "anotherUnknown": 5}
                """);
        assertStatus(400, resp);
    }

    // --- Audit ---

    @Test
    void emitsTaskMgmtUpdateEvent() {
        var agent = seedAgent();
        var taskId = seedTask(agent, "audited-update", "now");

        var events = EventLogger.captureMatchingForTest(e -> AGENT_NAME.equals(e.agentId()),
                _ -> assertIsOk(PATCH("/api/tasks/" + taskId, "application/json", """
                        {"description": "after update"}
                        """)));
        long count = events.stream()
                .filter(e -> e.category().equals("TASK_MGMT_UPDATE") && e.message().contains("audited-update"))
                .count();
        assertEquals(1L, count, "expected exactly one TASK_MGMT_UPDATE event");
    }

    // --- Remaining optional-string field branches ---

    @Test
    void updatesEnabledToolNames() {
        var agent = seedAgent();
        var taskId = seedTask(agent, "tools-task", "now");

        var resp = PATCH("/api/tasks/" + taskId, "application/json", """
                {"enabledToolNames": "filesystem,exec"}
                """);
        assertIsOk(resp);
        assertContentMatch("\"enabledToolNames\":\"filesystem,exec\"", resp);
    }

    @Test
    void anEntryNamingOneMcpActionIsStoredAndReadBackAsWritten() {
        var agent = seedAgent();
        var taskId = seedTask(agent, "narrowed-task", "now");

        var resp = PATCH("/api/tasks/" + taskId, "application/json", """
                {"enabledToolNames": ["mcp_gw/search_gmail_messages", "web_search"]}
                """);
        assertIsOk(resp);

        var view = JsonParser.parseString(getContent(GET("/api/tasks/" + taskId))).getAsJsonObject();
        assertEquals("[\"mcp_gw/search_gmail_messages\",\"web_search\"]", view.get("enabledToolNames").getAsString());
    }

    /** JCLAW-1407: a refused patch leaves a value an older write stored, and applies nothing else. */
    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', value = {
            "repeatLimit        | 5",
            "preCheck           | \"exit 0\"",
            "contextFromTaskIds | \"1,2,3\"",
            "workdir            | \"/tmp/x\"",
            "script             | \"echo hello\"",
            "noAgent            | false"
    })
    void refusesAnArgumentWhoseBehaviorIsNotBuilt(String key, String value) {
        var agent = seedAgent();
        var taskId = seedTask(agent, "unbuilt-task", "every 1h");
        seedUnbuiltValues(taskId);

        var resp = PATCH("/api/tasks/" + taskId, "application/json", """
                {"description": "changed", "%s": %s}
                """.formatted(key, value));
        assertStatus(400, resp);
        assertContentMatch("'" + key + "' is not available yet", resp);

        var body = getContent(PATCH("/api/tasks/" + taskId, "application/json", """
                {"paused": false}
                """));
        assertTrue(body.contains("\"description\":\"\""), body);
        assertTrue(body.contains("\"repeatLimit\":7"), body);
        assertTrue(body.contains("\"preCheck\":\"exit 1\""), body);
        assertTrue(body.contains("\"noAgent\":true"), body);
    }

    @Test
    void anExplicitNullUnbuiltArgumentIsIgnoredAndKeepsTheStoredValue() {
        var agent = seedAgent();
        var taskId = seedTask(agent, "unbuilt-null", "every 1h");
        seedUnbuiltValues(taskId);

        var resp = PATCH("/api/tasks/" + taskId, "application/json", """
                {"description": "changed", "repeatLimit": null, "preCheck": null}
                """);
        assertIsOk(resp);
        var body = getContent(resp);
        assertTrue(body.contains("\"description\":\"changed\""), body);
        assertTrue(body.contains("\"repeatLimit\":7"), body);
        assertTrue(body.contains("\"preCheck\":\"exit 1\""), body);
    }

    /** Stands in for a task written before JCLAW-1407, when the API still stored these. */
    private static void seedUnbuiltValues(Long taskId) {
        Tx.run(() -> {
            Task t = Task.findById(taskId);
            t.repeatLimit = 7;
            t.preCheck = "exit 1";
            t.noAgent = true;
            t.save();
            return null;
        });
    }

    @Test
    void updatesMultipleOptionalStringFieldsInOnePatch() {
        // One PATCH carries enabledToolNames + payloadType + modelId — exercises
        // multiple sequential body.has() branches in the same request.
        var agent = seedAgent();
        var taskId = seedTask(agent, "multi-field-task", "now");

        var resp = PATCH("/api/tasks/" + taskId, "application/json", """
                {"enabledToolNames": "filesystem", "payloadType": "markdown", "modelId": "m1"}
                """);
        assertIsOk(resp);
        var body = getContent(resp);
        assertTrue(body.contains("\"enabledToolNames\":\"filesystem\""));
        assertTrue(body.contains("\"payloadType\":\"markdown\""));
        assertTrue(body.contains("\"modelId\":\"m1\""));
    }

    // --- JCLAW-426: name rename ---

    @Test
    void updateNameRenamesTask() {
        var agent = seedAgent();
        var taskId = seedTask(agent, "old-name", "now");

        var resp = PATCH("/api/tasks/" + taskId, "application/json", """
                {"name": "new-name"}
                """);
        assertIsOk(resp);
        assertContentMatch("\"name\":\"new-name\"", resp);
    }

    @Test
    void rejectsBlankName() {
        var agent = seedAgent();
        var taskId = seedTask(agent, "keep", "now");

        var resp = PATCH("/api/tasks/" + taskId, "application/json", """
                {"name": "   "}
                """);
        assertStatus(400, resp);
        assertTrue(getContent(resp).contains("non-blank"),
                "400 body should explain name must be non-blank");
    }

    @Test
    void rejectsExplicitNullName() {
        var agent = seedAgent();
        var taskId = seedTask(agent, "keep", "now");

        var resp = PATCH("/api/tasks/" + taskId, "application/json", """
                {"name": null}
                """);
        assertStatus(400, resp);
    }

    @Test
    void rejectsDuplicateRecurringRename() {
        var agent = seedAgent();
        seedTask(agent, "alpha", "every 1h");
        var beta = seedTask(agent, "beta", "every 1h");

        // Renaming beta onto alpha's name collides (both recurring, same agent).
        var resp = PATCH("/api/tasks/" + beta, "application/json", """
                {"name": "alpha"}
                """);
        assertStatus(409, resp);
        assertTrue(getContent(resp).contains("already exists"),
                "409 body should name the conflict");
    }

    @Test
    void allowsRenameToOwnCurrentName() {
        var agent = seedAgent();
        var taskId = seedTask(agent, "samename", "every 1h");

        // Self is excluded from the duplicate check, so renaming to the current
        // name is accepted (not a 409 against itself).
        var resp = PATCH("/api/tasks/" + taskId, "application/json", """
                {"name": "samename"}
                """);
        assertIsOk(resp);
        assertContentMatch("\"name\":\"samename\"", resp);
    }

    // --- JF-294: a refused patch saves none of its fields ---

    /** The status with the error's code and message. */
    private static String refusal(Response resp) {
        var json = JsonParser.parseString(getContent(resp)).getAsJsonObject();
        return resp.status + " " + json.get("code").getAsString() + " " + json.get("message").getAsString();
    }

    /** Every column a patch can write, as committed. */
    private static String storedRow(Long taskId) {
        return Tx.run(() -> {
            Task t = Task.findById(taskId);
            return String.join(" | ", t.name, t.description, String.valueOf(t.type), t.scheduleDisplay,
                    Objects.toString(t.cronExpression), String.valueOf(t.intervalSeconds), String.valueOf(t.scheduledAt),
                    String.valueOf(t.nextRunAt), String.valueOf(t.paused), String.valueOf(t.autoDeleteOnComplete),
                    Objects.toString(t.delivery), Objects.toString(t.payloadType), Objects.toString(t.modelProvider),
                    Objects.toString(t.modelId), Objects.toString(t.enabledToolNames), Objects.toString(t.timezone),
                    Objects.toString(t.originChannel), String.valueOf(t.updatedAt));
        });
    }

    @Test
    void aPatchRefusedOnABlankNameSavesNoneOfItsOtherFields() {
        var agent = seedAgent();
        var taskId = seedTask(agent, "keep", "every 1h");
        var before = storedRow(taskId);

        var refused = PATCH("/api/tasks/" + taskId, "application/json", """
                {"schedule": "every 2h", "description": "changed", "paused": true, "name": "  "}
                """);

        assertEquals("400 invalid_request name must be non-blank", refusal(refused));
        assertEquals(before, storedRow(taskId));
    }

    /** The column counts an emoji as two characters, so 128 of them are one too many. */
    @ParameterizedTest
    @CsvSource({"256, 0", "0, 128"})
    void aPatchRefusedOnANameOverTheLimitSavesNoneOfItsOtherFields(int letters, int emojis) {
        var agent = seedAgent();
        var taskId = seedTask(agent, "keep", "every 1h");
        var before = storedRow(taskId);
        var name = "n".repeat(letters) + "\uD83D\uDD14".repeat(emojis);

        var refused = PATCH("/api/tasks/" + taskId, "application/json", """
                {"schedule": "every 2h", "description": "changed", "paused": true, "name": "%s"}
                """.formatted(name));

        assertEquals("400 invalid_request name must be at most 255 characters", refusal(refused));
        assertEquals(before, storedRow(taskId));
    }

    @ParameterizedTest
    @CsvSource({"255, 0", "1, 127"})
    void aRenameToANameOfExactlyTheLimitIsStored(int letters, int emojis) {
        var agent = seedAgent();
        var taskId = seedTask(agent, "short", "every 1h");
        var name = "n".repeat(letters) + "\uD83D\uDD14".repeat(emojis);

        assertIsOk(PATCH("/api/tasks/" + taskId, "application/json", """
                {"name": "%s"}
                """.formatted(name)));

        assertEquals(name, stored(taskId).name);
    }

    @Test
    void aPatchRefusedAsADuplicateNameSavesNoneOfItsOtherFields() {
        var agent = seedAgent();
        var alpha = seedTask(agent, "alpha", "every 1h");
        var beta = seedTask(agent, "beta", "every 1h");
        var before = storedRow(beta);

        var refused = PATCH("/api/tasks/" + beta, "application/json", """
                {"schedule": "every 2h", "description": "changed", "name": "alpha"}
                """);

        assertEquals("409 conflict A recurring task named 'alpha' already exists for this agent (id=" + alpha + ")",
                refusal(refused));
        assertEquals(before, storedRow(beta));
    }

    @Test
    void aRenameIsJudgedAgainstTheScheduleTheSamePatchSets() {
        var agent = seedAgent();
        var alpha = seedTask(agent, "alpha", "every 1h");

        // A one-shot task the patch makes recurring takes a recurring task's name: refused, and still one-shot.
        var oneShot = seedTask(agent, "beta", "now");
        var before = storedRow(oneShot);
        var refused = PATCH("/api/tasks/" + oneShot, "application/json", """
                {"schedule": "every 1h", "name": "alpha"}
                """);
        assertEquals("409 conflict A recurring task named 'alpha' already exists for this agent (id=" + alpha + ")",
                refusal(refused));
        assertEquals(before, storedRow(oneShot));

        // A recurring task the patch makes one-shot may take it: a one-shot name collides with nothing.
        var recurring = seedTask(agent, "gamma", "every 1h");
        var renamed = PATCH("/api/tasks/" + recurring, "application/json", """
                {"schedule": "now", "name": "alpha"}
                """);
        assertIsOk(renamed);
        var view = JsonParser.parseString(getContent(renamed)).getAsJsonObject();
        assertEquals(List.of("alpha", "IMMEDIATE"),
                List.of(view.get("name").getAsString(), view.get("type").getAsString()));
    }

    @Test
    void aPatchThatPassesEveryCheckAppliesEveryField() {
        var agent = seedAgent();
        var taskId = seedTask(agent, "all-fields", "every 1h");

        var saved = PATCH("/api/tasks/" + taskId, "application/json", """
                {"schedule": "every 2h", "name": "renamed", "description": "changed", "paused": true,
                 "payloadType": "markdown", "timezone": "Asia/Tokyo"}
                """);

        assertIsOk(saved);
        var view = JsonParser.parseString(getContent(saved)).getAsJsonObject();
        assertEquals(List.of("renamed", "changed", "INTERVAL", "7200", "true", "markdown", "Asia/Tokyo"),
                List.of(view.get("name").getAsString(), view.get("description").getAsString(),
                        view.get("type").getAsString(), view.get("intervalSeconds").getAsString(),
                        view.get("paused").getAsString(), view.get("payloadType").getAsString(),
                        view.get("timezone").getAsString()));
    }
}
