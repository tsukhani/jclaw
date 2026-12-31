import com.github.kagkarlsson.scheduler.task.TaskInstanceId;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import models.Task;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.mvc.Http.Cookie;
import play.mvc.Http.Request;
import play.mvc.Http.Response;
import play.test.Fixtures;
import play.test.FunctionalTest;
import services.ConfigService;
import services.TaskSchedulingServiceTestHooks;
import services.TimezoneResolver;
import services.Tx;
import utils.AppClock;

import java.io.ByteArrayInputStream;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * JCLAW-818: a bare local date-time PATCH must resolve the fire instant in
 * the task's own timezone, not the server default. Regression guard for
 * {@code scheduleUpdate} switching from the 1-arg (server-zone)
 * {@link services.ScheduleShorthandParser#parse(String)} to the zone-aware
 * 2-arg overload {@code create()} already uses.
 */
class ApiTasksControllerScheduleTimezoneTest extends FunctionalTest {

    private final TaskToolTest.RecordingSchedulerStub stub = new TaskToolTest.RecordingSchedulerStub();

    @BeforeEach
    void setup() {
        Fixtures.deleteDatabase();
        TaskSchedulingServiceTestHooks.setSchedulerClient(stub.proxy());
        AuthFixture.seedAdminPassword("changeme");
        var resp = POST("/api/auth/login", "application/json", """
                {"username": "admin", "password": "changeme"}
                """);
        assertIsOk(resp);
    }

    @AfterEach
    void tearDown() {
        TaskSchedulingServiceTestHooks.reset();
    }

    private Long seedAgent() {
        var resp = POST("/api/agents", "application/json", """
                {"name": "tz-sched-agent", "modelProvider": "openrouter", "modelId": "gpt-4.1"}
                """);
        assertIsOk(resp);
        return Long.parseLong(extractId(getContent(resp)));
    }

    private static String extractId(String json) {
        var m = Pattern.compile("\"id\":(\\d+)").matcher(json);
        if (!m.find()) throw new AssertionError("no id in: " + json);
        return m.group(1);
    }

    @Test
    void bareDatetimeResolvesInTaskZoneNotServerZone() {
        var agent = seedAgent();

        // Pick a task zone whose offset at the target local time differs from
        // the server default, so a regression that resolved against the server
        // zone would compute a different instant and fail the assertion below.
        // Etc/GMT-14 (UTC+14) and Etc/GMT+12 (UTC-12) are 26h apart, so no
        // single server zone can match both — at least one always differs.
        var local = "2035-03-14T09:30";
        var ldt = LocalDateTime.parse(local);
        var serverInstant = ldt.atZone(ZoneId.systemDefault()).toInstant();
        var far = ZoneId.of("Etc/GMT-14");
        var taskZone = ldt.atZone(far).toInstant().equals(serverInstant)
                ? ZoneId.of("Etc/GMT+12") : far;
        var expected = ldt.atZone(taskZone).toInstant().toString();

        // Seed a task carrying the task zone (create persists timezone for all
        // types). Then PATCH only the bare local date-time schedule.
        var seed = POST("/api/tasks", "application/json", """
                {"agentId": %d, "name": "tz-task", "schedule": "now", "timezone": "%s"}
                """.formatted(agent, taskZone.getId()));
        assertIsOk(seed);
        var taskId = extractId(getContent(seed));

        var resp = PATCH("/api/tasks/" + taskId, "application/json", """
                {"schedule": "%s"}
                """.formatted(local));
        assertIsOk(resp);
        var body = getContent(resp);
        assertContentMatch("\"type\":\"SCHEDULED\"", resp);
        // nextRunAt mirrors the resolved scheduledAt instant (UTC ISO). It must
        // equal the task-zone interpretation, not the server-zone one.
        assertTrue(body.contains("\"nextRunAt\":\"" + expected + "\""),
                "expected nextRunAt " + expected + " (task zone " + taskZone.getId()
                        + "); got: " + body);
    }

    /**
     * Play 1.x FunctionalTest ships no PATCH helper — mirror the PUT
     * implementation locally (same shape, different verb), reflecting the
     * private static {@code savedCookies} to carry the login session.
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

    /**
     * JCLAW-1106: a per-task zone was accepted at create but dropped on PATCH —
     * applyOptionalFieldUpdates never read the key, so a timezone-only patch fell
     * through to "No patchable fields in body". These pin set, clear and reject.
     */
    @Test
    void timezoneOnlyPatchIsAcceptedAndPersisted() {
        var agent = seedAgent();
        var created = POST("/api/tasks", "application/json", """
                {"agentId": %d, "name": "tz-patch", "schedule": "now", "timezone": "Asia/Tokyo"}
                """.formatted(agent));
        assertIsOk(created);
        var taskId = extractId(getContent(created));

        var resp = PATCH("/api/tasks/" + taskId, "application/json", """
                {"timezone": "America/New_York"}
                """);
        assertIsOk(resp);
        assertTrue(getContent(resp).contains("America/New_York"),
                "the patched zone should come back on the task: " + getContent(resp));
    }

    @Test
    void anExplicitNullClearsThePerTaskZone() {
        var agent = seedAgent();
        var created = POST("/api/tasks", "application/json", """
                {"agentId": %d, "name": "tz-clear", "schedule": "now", "timezone": "Asia/Tokyo"}
                """.formatted(agent));
        assertIsOk(created);
        var taskId = extractId(getContent(created));

        var resp = PATCH("/api/tasks/" + taskId, "application/json", """
                {"timezone": null}
                """);
        assertIsOk(resp);
        // The override is gone; effectiveTimezone still resolves through the
        // default chain, so the response carries a zone either way — what must
        // NOT survive is the task's own Tokyo override.
        assertFalse(getContent(resp).contains("\"timezone\":\"Asia/Tokyo\""),
                "the per-task override should be cleared: " + getContent(resp));
    }

    @Test
    void anInvalidZoneIsRejectedOnPatchNotJustOnCreate() {
        var agent = seedAgent();
        var created = POST("/api/tasks", "application/json", """
                {"agentId": %d, "name": "tz-bad", "schedule": "now"}
                """.formatted(agent));
        assertIsOk(created);
        var taskId = extractId(getContent(created));

        var resp = PATCH("/api/tasks/" + taskId, "application/json", """
                {"timezone": "Not/AZone"}
                """);
        assertStatus(400, resp);
        // Assert the REASON, not just the status: before this fix an unknown
        // timezone was ignored, so the request fell through to "No patchable
        // fields in body" — also a 400. Status alone cannot tell the two apart.
        assertEquals(refusalOf("Not/AZone"), json(resp).get("message").getAsString());
    }

    // JF-1451: a task's zone takes what app.timezone takes, an IANA name. ZoneId.of also parses offsets such as UTC+8,
    // which no zone list offers and which keep no daylight saving.

    @Test
    void creatingATaskWithAnOffsetZoneIsRefusedAndNamesWhatIsAccepted() {
        var agent = seedAgent();

        var resp = POST("/api/tasks", "application/json", """
                {"agentId": %d, "name": "tz-offset", "schedule": "0 0 9 * * *", "timezone": "UTC+8"}
                """.formatted(agent));

        assertStatus(400, resp);
        var body = json(resp);
        assertEquals("invalid_request", body.get("code").getAsString());
        assertEquals(refusalOf("UTC+8"), body.get("message").getAsString());
        assertEquals(0L, (long) Tx.run(() -> Task.count("name = ?1", "tz-offset")));
    }

    @Test
    void creatingATaskWithAnIanaZoneStoresIt() {
        var agent = seedAgent();

        var resp = POST("/api/tasks", "application/json", """
                {"agentId": %d, "name": "tz-iana", "schedule": "0 0 9 * * *", "timezone": "Asia/Kuala_Lumpur"}
                """.formatted(agent));

        assertIsOk(resp);
        var body = json(resp);
        assertEquals("Asia/Kuala_Lumpur", body.get("timezone").getAsString());
        assertEquals("Asia/Kuala_Lumpur", body.get("effectiveTimezone").getAsString());
    }

    @Test
    void patchingAnOffsetZoneIsRefusedAndTheStoredZoneStays() {
        var taskId = seedTaskIn("Asia/Tokyo");

        var resp = PATCH("/api/tasks/" + taskId, "application/json", """
                {"timezone": "UTC+8"}
                """);

        assertStatus(400, resp);
        assertEquals(refusalOf("UTC+8"), json(resp).get("message").getAsString());
        assertEquals("Asia/Tokyo", Tx.run(() -> Task.<Task>findById(Long.valueOf(taskId)).timezone));
    }

    @Test
    void patchingAnIanaZoneStoresIt() {
        var taskId = seedTaskIn("Asia/Tokyo");

        var resp = PATCH("/api/tasks/" + taskId, "application/json", """
                {"timezone": "Asia/Kuala_Lumpur"}
                """);

        assertIsOk(resp);
        assertEquals("Asia/Kuala_Lumpur", json(resp).get("timezone").getAsString());
        assertEquals("Asia/Kuala_Lumpur", Tx.run(() -> Task.<Task>findById(Long.valueOf(taskId)).timezone));
    }

    // JF-1452: a CRON task's next fire is computed in its zone, so a zone-only patch re-registers its row. The request
    // reads the clock on the server's thread, which AppClock.runWith does not reach, so the fire is checked by its
    // local time: Tokyo (+09:00) and Kuala Lumpur (+08:00) keep no daylight saving, and 09:00 in Tokyo is 08:00 there.

    private static final ZoneId KUALA_LUMPUR = ZoneId.of("Asia/Kuala_Lumpur");

    @Test
    void patchingOnlyTheZoneOfACronTaskReRegistersItsRowAtNineInTheNewZone() {
        var taskId = seedTaskIn("Asia/Tokyo");
        assertEquals(List.of(LocalTime.of(8, 0)), scheduledLocalTimesIn(KUALA_LUMPUR));
        stub.schedules.clear();
        var requestedAt = AppClock.now();

        var resp = PATCH("/api/tasks/" + taskId, "application/json", """
                {"timezone": "Asia/Kuala_Lumpur"}
                """);

        assertIsOk(resp);
        assertEquals(List.of(taskId), stub.cancels.stream().map(TaskInstanceId::getId).toList());
        assertEquals(List.of(LocalTime.of(9, 0)), scheduledLocalTimesIn(KUALA_LUMPUR));
        var fire = stub.schedules.getFirst().when();
        assertTrue(fire.isAfter(requestedAt) && !fire.isAfter(AppClock.now().plus(Duration.ofDays(1))),
                "the next 09:00, not a later one: " + fire + " for a patch at " + requestedAt);
    }

    @Test
    void patchingOnlyTheZoneOfAnIntervalTaskLeavesItsRowAlone() {
        var created = POST("/api/tasks", "application/json", """
                {"agentId": %d, "name": "tz-interval", "schedule": "every 1h", "timezone": "Asia/Tokyo"}
                """.formatted(seedAgent()));
        assertIsOk(created);
        var taskId = extractId(getContent(created));
        assertEquals(1, stub.schedules.size());
        stub.schedules.clear();

        var resp = PATCH("/api/tasks/" + taskId, "application/json", """
                {"timezone": "Asia/Kuala_Lumpur"}
                """);

        assertIsOk(resp);
        assertEquals("Asia/Kuala_Lumpur", Tx.run(() -> Task.<Task>findById(Long.valueOf(taskId)).timezone));
        // Re-registering an INTERVAL task fires it at once, and its zone moves none of its fires.
        assertEquals(List.of(), stub.cancels);
        assertEquals(List.of(), stub.schedules);
    }

    // JF-53: 09:30 on 2035-03-14 is 13:30Z in New York and 00:30Z in Tokyo.
    @Test
    void aPatchThatClearsTheZoneReadsItsDateTimeInTheDefaultZone() {
        var taskId = seedTaskIn("Asia/Tokyo");
        stub.schedules.clear();
        Tx.run(() -> ConfigService.set(TimezoneResolver.CONFIG_KEY, "America/New_York"));
        try {
            var resp = PATCH("/api/tasks/" + taskId, "application/json", """
                    {"schedule": "2035-03-14T09:30", "timezone": null}
                    """);

            assertIsOk(resp);
            var body = json(resp);
            assertTrue(body.get("timezone").isJsonNull(), body::toString);
            assertEquals("America/New_York", body.get("effectiveTimezone").getAsString());
            assertEquals("2035-03-14T13:30:00Z", body.get("nextRunAt").getAsString());
            assertEquals(List.of(Instant.parse("2035-03-14T13:30:00Z")),
                    stub.schedules.stream().map(TaskToolTest.RecordingSchedulerStub.ScheduleCall::when).toList());
        } finally {
            Tx.run(() -> ConfigService.delete(TimezoneResolver.CONFIG_KEY));
        }
    }

    private List<LocalTime> scheduledLocalTimesIn(ZoneId zone) {
        return stub.schedules.stream().map(c -> LocalTime.ofInstant(c.when(), zone)).toList();
    }

    private String seedTaskIn(String zone) {
        var created = POST("/api/tasks", "application/json", """
                {"agentId": %d, "name": "tz-seed", "schedule": "0 0 9 * * *", "timezone": "%s"}
                """.formatted(seedAgent(), zone));
        assertIsOk(created);
        return extractId(getContent(created));
    }

    private static String refusalOf(String zone) {
        return "Invalid timezone '" + zone + "'. Use an IANA name from GET /api/timezones, such as "
                + "'Asia/Kuala_Lumpur' or 'UTC'. An offset such as 'UTC+8' or '+08:00' is not accepted.";
    }

    private static JsonObject json(Response resp) {
        return JsonParser.parseString(getContent(resp)).getAsJsonObject();
    }
}
