import com.google.gson.JsonParser;
import models.Task;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import play.test.Fixtures;
import play.test.FunctionalTest;
import services.EventLogger;
import services.TaskSteps;
import services.Tx;

import java.util.List;
import java.util.regex.Pattern;

/**
 * Functional HTTP tests for {@code POST /api/tasks} (JCLAW-294).
 *
 * <p>Drives the controller via {@code POST(url, contentType, body)} the
 * way {@code ApiAgentsControllerTest} does; agent seed and login share
 * the existing AuthFixture pattern. Each test deletes the DB up-front
 * so they're independent.
 */
class ApiTasksControllerCreateTest extends FunctionalTest {

    private static final String AGENT_NAME = "task-create-agent";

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
        var body = """
                {"username": "admin", "password": "changeme"}
                """;
        var response = POST("/api/auth/login", "application/json", body);
        assertIsOk(response);
    }

    private Long seedAgent() {
        var resp = POST("/api/agents", "application/json", """
                {"name": "%s", "modelProvider": "openrouter", "modelId": "gpt-4.1"}
                """.formatted(AGENT_NAME));
        assertIsOk(resp);
        var id = extractId(getContent(resp));
        return Long.parseLong(id);
    }

    private static String extractId(String json) {
        var m = Pattern.compile("\"id\":(\\d+)").matcher(json);
        if (!m.find()) throw new AssertionError("no id in: " + json);
        return m.group(1);
    }

    // --- Happy paths ---

    @Test
    void createImmediate() {
        var agentId = seedAgent();
        var resp = POST("/api/tasks", "application/json", """
                {"agentId": %d, "name": "immediate-task", "description": "Do it now",
                 "schedule": "now"}
                """.formatted(agentId));
        assertIsOk(resp);
        assertContentMatch("\"type\":\"IMMEDIATE\"", resp);
        assertContentMatch("\"name\":\"immediate-task\"", resp);
        assertContentMatch("\"scheduleDisplay\":\"now\"", resp);
        assertContentMatch("\"status\":\"PENDING\"", resp);
        // Plumbing fields default to null/false.
        assertContentMatch("\"noAgent\":false", resp);
    }

    /**
     * Schedule-shorthand happy paths that share the seed + POST + 200 + two
     * assertContentMatch skeleton: a bare duration ("2h" → SCHEDULED with
     * scheduleDisplay), a 6-field Spring cron and an @-shortcut cron (both
     * CRON with the cronExpression echoed back). The second expected match
     * is a regex — the cron-star case escapes the literal asterisks.
     */
    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', value = {
            "ScheduledBareDuration | later-task   | 2h          | \"type\":\"SCHEDULED\" | \"scheduleDisplay\":\"2h\"",
            "CronSpring6Field      | morning-task | 0 0 9 * * * | \"type\":\"CRON\"      | \"cronExpression\":\"0 0 9 \\* \\* \\*\"",
            "CronAtShortcut        | daily-task   | @daily      | \"type\":\"CRON\"      | \"cronExpression\":\"@daily\""
    })
    void createWithScheduleShorthand(String label, String name, String schedule,
                                     String expectedType, String expectedField) {
        var agentId = seedAgent();
        var resp = POST("/api/tasks", "application/json", """
                {"agentId": %d, "name": "%s", "schedule": "%s"}
                """.formatted(agentId, name, schedule));
        assertIsOk(resp);
        assertContentMatch(expectedType, resp);
        assertContentMatch(expectedField, resp);
    }

    @Test
    void createIntervalEveryDuration() {
        var agentId = seedAgent();
        var resp = POST("/api/tasks", "application/json", """
                {"agentId": %d, "name": "every-30m", "schedule": "every 30m"}
                """.formatted(agentId));
        assertIsOk(resp);
        assertContentMatch("\"type\":\"INTERVAL\"", resp);
        assertContentMatch("\"intervalSeconds\":1800", resp);
        assertContentMatch("\"scheduleDisplay\":\"every 30m\"", resp);
    }

    @Test
    void createWithPlumbingFieldsRoundTrips() {
        var agentId = seedAgent();
        var resp = POST("/api/tasks", "application/json", """
                {"agentId": %d, "name": "full-task", "schedule": "@hourly",
                 "delivery": "telegram:12345", "payloadType": "json",
                 "modelProvider": "openrouter", "modelId": "claude-sonnet-4-6",
                 "enabledToolNames": "[\\"web_search\\"]",
                 "workdir": null, "noAgent": null, "repeatLimit": null}
                """.formatted(agentId));
        assertIsOk(resp);
        assertContentMatch("\"delivery\":\"telegram:12345\"", resp);
        assertContentMatch("\"payloadType\":\"json\"", resp);
        assertContentMatch("\"modelProvider\":\"openrouter\"", resp);
        assertContentMatch("\"modelId\":\"claude-sonnet-4-6\"", resp);
        assertContentMatch("\"noAgent\":false", resp);
    }

    @Test
    void createWithDescriptionAsAListStoresTheSteps() {
        var agentId = seedAgent();
        var resp = POST("/api/tasks", "application/json", """
                {"agentId": %d, "name": "steps-task", "schedule": "@hourly",
                 "description": ["Fetch the orders", "Post a summary"]}
                """.formatted(agentId));
        assertIsOk(resp);
        var stored = JsonParser.parseString(getContent(resp)).getAsJsonObject().get("description").getAsString();
        assertEquals(List.of("Fetch the orders", "Post a summary"), TaskSteps.parse(stored));
    }

    /** JCLAW-1407: nothing at fire time reads these, so the write refuses rather than stores them. */
    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', value = {
            "repeatLimit        | 5",
            "preCheck           | \"true\"",
            "contextFromTaskIds | \"[1,2]\"",
            "workdir            | \"/tmp/wd\"",
            "script             | \"echo hi\"",
            "noAgent            | true",
            "noAgent            | false"
    })
    void rejectsAnArgumentWhoseBehaviorIsNotBuilt(String key, String value) {
        var agentId = seedAgent();
        var resp = POST("/api/tasks", "application/json", """
                {"agentId": %d, "name": "unbuilt", "schedule": "@hourly", "%s": %s}
                """.formatted(agentId, key, value));
        assertStatus(400, resp);
        assertContentMatch("'" + key + "' is not available yet", resp);
        assertEquals(0L, (long) Tx.run(() -> Task.count("name = ?1", "unbuilt")));
    }

    @Test
    void createHonorsPaused() {
        var agentId = seedAgent();
        var resp = POST("/api/tasks", "application/json", """
                {"agentId": %d, "name": "created-paused", "schedule": "every 30m", "paused": true}
                """.formatted(agentId));
        assertIsOk(resp);
        assertContentMatch("\"paused\":true", resp);
        // A paused task has no next fire until it is resumed.
        assertContentMatch("\"nextRunAt\":null", resp);
        Task saved = Tx.run(() -> Task.findById(Long.valueOf(extractId(getContent(resp)))));
        assertTrue(saved.paused, "the persisted row must be paused, not just the response");
    }

    @Test
    void createWithoutPausedStartsLive() {
        var agentId = seedAgent();
        var resp = POST("/api/tasks", "application/json", """
                {"agentId": %d, "name": "created-live", "schedule": "every 30m"}
                """.formatted(agentId));
        assertIsOk(resp);
        assertContentMatch("\"paused\":false", resp);
    }

    // --- 400 paths ---

    @Test
    void rejectsMissingAgentId() {
        var resp = POST("/api/tasks", "application/json", """
                {"name": "x", "schedule": "now"}
                """);
        assertStatus(400, resp);
    }

    @Test
    void rejectsNonexistentAgent() {
        var resp = POST("/api/tasks", "application/json", """
                {"agentId": 999999, "name": "x", "schedule": "now"}
                """);
        assertStatus(400, resp);
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', value = {
            "rejectsMissingName     | {\"agentId\": %d, \"schedule\": \"now\"}",
            "rejectsBlankName       | {\"agentId\": %d, \"name\": \"   \", \"schedule\": \"now\"}",
            "rejectsMissingSchedule | {\"agentId\": %d, \"name\": \"x\"}",
            "rejectsGarbageSchedule | {\"agentId\": %d, \"name\": \"x\", \"schedule\": \"tomorrow\"}"
    })
    void rejectsInvalidTaskBody(String label, String bodyTemplate) {
        var agentId = seedAgent();
        var resp = POST("/api/tasks", "application/json", bodyTemplate.formatted(agentId));
        assertStatus(400, resp);
    }

    /** The column counts an emoji as two characters, so 128 of them are one too many. */
    @ParameterizedTest
    @CsvSource({"256, 0", "0, 128"})
    void rejectsANameOverTheLimitAndStoresNothing(int letters, int emojis) {
        var agentId = seedAgent();
        var name = "n".repeat(letters) + "\uD83D\uDD14".repeat(emojis);

        var resp = POST("/api/tasks", "application/json", """
                {"agentId": %d, "name": "%s", "schedule": "2h"}
                """.formatted(agentId, name));

        assertStatus(400, resp);
        var error = JsonParser.parseString(getContent(resp)).getAsJsonObject();
        assertEquals("invalid_request", error.get("code").getAsString());
        assertEquals("name must be at most 255 characters", error.get("message").getAsString());
        assertEquals(0L, (long) Tx.run(() -> Task.count("name = ?1", name)));
    }

    @ParameterizedTest
    @CsvSource({"255, 0", "1, 127"})
    void acceptsANameOfExactlyTheLimit(int letters, int emojis) {
        var agentId = seedAgent();
        var name = "n".repeat(letters) + "\uD83D\uDD14".repeat(emojis);

        var resp = POST("/api/tasks", "application/json", """
                {"agentId": %d, "name": "%s", "schedule": "2h"}
                """.formatted(agentId, name));

        assertIsOk(resp);
        assertEquals(name, JsonParser.parseString(getContent(resp)).getAsJsonObject().get("name").getAsString());
        assertEquals(1L, (long) Tx.run(() -> Task.count("name = ?1", name)));
    }

    @Test
    void rejectsUnknownDeliveryChannel() {
        // JCLAW-417: email is not a dispatcher channel — the write boundary
        // rejects it and points at tool: (e.g. tool:send_gmail_message).
        var agentId = seedAgent();
        var resp = POST("/api/tasks", "application/json", """
                {"agentId": %d, "name": "bad-delivery", "schedule": "now", "delivery": "email:foo@bar.com"}
                """.formatted(agentId));
        assertStatus(400, resp);
        assertTrue(getContent(resp).toLowerCase().contains("delivery channel"), getContent(resp));
    }

    @Test
    void acceptsToolDelivery() {
        // JCLAW-417: tool:<name> is a valid delivery kind (the agent self-delivers).
        var agentId = seedAgent();
        var resp = POST("/api/tasks", "application/json", """
                {"agentId": %d, "name": "tool-delivery", "schedule": "now", "delivery": "tool:send_gmail_message"}
                """.formatted(agentId));
        assertIsOk(resp);
        assertTrue(getContent(resp).contains("tool:send_gmail_message"), getContent(resp));
    }

    @Test
    void rejectsUnixFiveFieldCronWithPrependHint() {
        var agentId = seedAgent();
        var resp = POST("/api/tasks", "application/json", """
                {"agentId": %d, "name": "x", "schedule": "0 9 \\u002A \\u002A \\u002A"}
                """.formatted(agentId));
        assertStatus(400, resp);
        var body = getContent(resp);
        // Hint should surface the 5-field count and the prepend-0 fix.
        assertTrue(body.contains("5 fields"),
                "400 body should call out 5-field count; got: " + body);
    }

    // --- 409 conflict (recurring duplicate) ---

    @Test
    void rejectsDuplicateRecurringIntervalName() {
        var agentId = seedAgent();
        var first = POST("/api/tasks", "application/json", """
                {"agentId": %d, "name": "dup-task", "schedule": "every 1h"}
                """.formatted(agentId));
        assertIsOk(first);

        var second = POST("/api/tasks", "application/json", """
                {"agentId": %d, "name": "dup-task", "schedule": "every 2h"}
                """.formatted(agentId));
        assertStatus(409, second);
        // The 409 body surfaces a conflicting task's id so operators can target it.
        // Assert an id is reported (the controller returns the oldest match via
        // findRecurringConflicts' ORDER BY id) rather than a specific value — the
        // JVM's test DB, which keeps earlier classes' rows, can't guarantee this agent sees only our own task.
        var body = getContent(second);
        // Assert on the PARSED envelope message, not the raw body: ApiResponses
        // serializes through Gson, which HTML-escapes '=' to =, so a raw
        // body.contains("id=") never matches even though the id is present.
        // Every real consumer (frontend $fetch / JSON.parse) un-escapes it.
        var message = JsonParser.parseString(body)
                .getAsJsonObject().get("message").getAsString();
        assertTrue(message.contains("id="),
                "409 message should surface a conflicting task id; got: " + body);
    }

    @Test
    void rejectsDuplicateRecurringCronName() {
        var agentId = seedAgent();
        var first = POST("/api/tasks", "application/json", """
                {"agentId": %d, "name": "dup-cron", "schedule": "@hourly"}
                """.formatted(agentId));
        assertIsOk(first);

        // Even with a different cron expression, same (name, agent) on a
        // recurring type collides.
        var second = POST("/api/tasks", "application/json", """
                {"agentId": %d, "name": "dup-cron", "schedule": "@daily"}
                """.formatted(agentId));
        assertStatus(409, second);
    }

    @Test
    void allowsDuplicateOneShotName() {
        var agentId = seedAgent();
        // IMMEDIATE + SCHEDULED are one-shot — duplicate names are inert and accepted.
        assertIsOk(POST("/api/tasks", "application/json", """
                {"agentId": %d, "name": "same-name", "schedule": "now"}
                """.formatted(agentId)));
        assertIsOk(POST("/api/tasks", "application/json", """
                {"agentId": %d, "name": "same-name", "schedule": "now"}
                """.formatted(agentId)));
        assertIsOk(POST("/api/tasks", "application/json", """
                {"agentId": %d, "name": "same-name", "schedule": "1h"}
                """.formatted(agentId)));
    }

    @Test
    void recurringNameAcrossDifferentAgentsIsNotAConflict() {
        var agentA = seedAgent();
        var resp = POST("/api/agents", "application/json", """
                {"name": "task-create-agent-2", "modelProvider": "openrouter", "modelId": "gpt-4.1"}
                """);
        assertIsOk(resp);
        var agentB = Long.parseLong(extractId(getContent(resp)));

        assertIsOk(POST("/api/tasks", "application/json", """
                {"agentId": %d, "name": "shared-name", "schedule": "every 1h"}
                """.formatted(agentA)));
        // Same name on a different agent is fine — agent isolation.
        assertIsOk(POST("/api/tasks", "application/json", """
                {"agentId": %d, "name": "shared-name", "schedule": "every 1h"}
                """.formatted(agentB)));
    }

    // --- Audit ---

    @Test
    void emitsTaskMgmtCreateEvent() {
        var agentId = seedAgent();
        var events = EventLogger.captureMatchingForTest(e -> AGENT_NAME.equals(e.agentId()),
                _ -> assertIsOk(POST("/api/tasks", "application/json", """
                        {"agentId": %d, "name": "audited-task", "schedule": "now"}
                        """.formatted(agentId))));
        long count = events.stream()
                .filter(e -> e.category().equals("TASK_MGMT_CREATE") && e.message().contains("audited-task"))
                .count();
        assertEquals(1L, count, "expected exactly one TASK_MGMT_CREATE event");
    }
}
