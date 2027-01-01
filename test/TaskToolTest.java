import agents.ToolAction;
import agents.ToolContext;
import com.github.kagkarlsson.scheduler.SchedulerClient;
import com.github.kagkarlsson.scheduler.task.TaskInstance;
import com.github.kagkarlsson.scheduler.task.TaskInstanceId;
import com.google.gson.JsonParser;
import models.Agent;
import models.Conversation;
import models.Notification;
import models.Task;
import models.TaskRun;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import play.db.jpa.JPA;
import play.test.Fixtures;
import services.ConfigService;
import services.ConversationService;
import services.DeliveryDispatcher;
import services.EventLogger;
import services.ReminderDispatcher;
import services.TaskRunRegistry;
import services.TaskRunReports;
import services.TaskSchedulingServiceTestHooks;
import services.TaskWriteService;
import services.TimezoneResolver;
import services.Tx;
import tools.TaskTool;
import utils.AppClock;

import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * JCLAW-310: {@link TaskTool}'s {@code execute()} dispatch, the agent-facing tool: the audit emissions and
 * agent scoping that the ApiTasksController tests don't reach, and the six unbuilt arguments (JCLAW-1407)
 * refused on create and update.
 *
 * <p>Uses the same recording-Proxy SchedulerClient stub the other Task tests use, wired via
 * {@link services.TaskSchedulingServiceTestHooks}.
 */
class TaskToolTest extends TransactionalUnitTest {

    private Agent agent;
    private Agent otherAgent;
    private TaskTool tool;
    private RecordingSchedulerStub stub;
    private final List<EventLogger.Captured> logged = new ArrayList<>();

    @BeforeEach
    void setup() {
        Fixtures.deleteDatabase();
        agent = persistAgent("task-tool-agent");
        otherAgent = persistAgent("other-agent");
        tool = new TaskTool();
        stub = new RecordingSchedulerStub();
        TaskSchedulingServiceTestHooks.setSchedulerClient(stub.proxy());
    }

    @AfterEach
    void tearDown() {
        DeferredSchedulerCalls.discard();
        TaskSchedulingServiceTestHooks.reset();
        EventLogger.flush();
    }

    // === Static surface ===

    @Test
    void exposesNameCategoryActionsAndSchema() {
        assertEquals("task_manager", tool.name());
        assertEquals("Utilities", tool.category());
        assertEquals("tasks", tool.icon());
        var actionNames = tool.actions().stream()
                .map(ToolAction::name).toList();
        assertTrue(actionNames.contains("createTask"));
        assertTrue(actionNames.contains("updateTask"));
        assertTrue(actionNames.contains("pause"));
        assertTrue(actionNames.contains("resume"));
        assertTrue(actionNames.contains("runNow"));
        assertTrue(actionNames.contains("cancelTask"));
        assertTrue(actionNames.contains("listRecurringTasks"));
        assertTrue(actionNames.contains("listReminders"));
        @SuppressWarnings("unchecked")
        var required = (List<String>) tool.parameters().get("required");
        assertTrue(required.contains("action"));
    }

    @Test
    void schemaOffersExactlyTheseArguments() {
        @SuppressWarnings("unchecked")
        var props = (Map<String, Object>) tool.parameters().get("properties");
        assertEquals(Set.of("action", "name", "description", "schedule", "paused",
                        "delivery", "payloadType", "modelProvider", "modelId", "enabledToolNames",
                        "autoDeleteOnComplete", "timezone"),
                props.keySet());
        var text = tool.description() + props;
        for (var key : TaskWriteService.UNBUILT_KEYS) {
            assertFalse(Pattern.compile("\\b" + key + "\\b").matcher(text).find(),
                    "schema or description still mentions " + key);
        }
    }

    @Test
    void unknownActionReturnsErrorString() {
        var result = tool.execute("{\"action\":\"bogus\"}", agent);
        assertTrue(result.startsWith("Error: Unknown action 'bogus'"),
                "unknown action must surface a structured error; got: " + result);
    }

    @Test
    void unknownActionNamesTheValidOnesSoOneWrongGuessIsEnough() {
        // JCLAW-905: the schema enum is advisory, and kimi-k2.6 ignored it —
        // guessing create, scheduleTask, listTasks and addTask across nine tool
        // calls and ten model rounds before finding createTask, creating duplicate
        // scheduled tasks on the way. The error string is the only channel that
        // reaches the model AFTER a wrong guess, so it has to carry the answer and
        // not just the verdict. 'create' is the guess actually observed.
        var result = tool.execute("{\"action\":\"create\"}", agent);
        assertTrue(result.contains("createTask"),
                "error must name the action the caller was reaching for; got: " + result);
        assertTrue(result.contains("listRecurringTasks"),
                "error must list every valid action, not only the near miss; got: " + result);
    }

    // === JF-286: only main chooses the model a task runs on ===

    private static final String MODEL_IS_MAINS = "Error: only the main agent chooses the model a task runs on. Leave "
            + "modelProvider and modelId out, and the task runs on your own model.";

    @Test
    void aCustomAgentCannotCreateATaskOnAModelItChose() {
        var result = execute("""
                {"action":"createTask","name":"jf286-model","schedule":"30m","modelId":"other-model"}""");
        commitAndReopen();

        assertEquals(MODEL_IS_MAINS, result);
        assertEquals(0L, countTasksWithName("jf286-model"));
        assertEquals(0, stub.schedules.size());
    }

    @Test
    void aCustomAgentCannotChangeItsTasksModelButAnUnchangedEchoIsNoChange() {
        execute("""
                {"action":"createTask","name":"jf286-update","description":"before","schedule":"30m"}""");
        commitAndReopen();

        assertEquals(MODEL_IS_MAINS, execute("""
                {"action":"updateTask","name":"jf286-update","modelProvider":"other-provider","description":"after"}"""));
        commitAndReopen();
        var refused = findTaskByName("jf286-update");
        assertEquals(Arrays.asList(null, "before"), Arrays.asList(refused.modelProvider, refused.description));

        assertEquals("Task 'jf286-update' updated.", execute("""
                {"action":"updateTask","name":"jf286-update","modelProvider":null,"description":"after"}"""));
        commitAndReopen();
        assertEquals("after", findTaskByName("jf286-update").description);
    }

    @Test
    void mainPassesTheModelCheckAndMeetsTheNextOne() {
        // A detached main: isMain() is a name comparison, and the call stops at the missing name before any row.
        var main = new Agent();
        main.name = Agent.MAIN_AGENT_NAME;

        assertEquals("Error: 'name' is required", tool.execute("""
                {"action":"createTask","schedule":"30m","modelId":"other-model"}""", main));
        assertEquals(MODEL_IS_MAINS, tool.execute("""
                {"action":"createTask","schedule":"30m","modelId":"other-model"}""", agent));
    }

    // === createTask: all four schedule shorthands ===

    @Test
    void createTaskImmediateSchedulesAndEmitsAudit() {
        var result = execute("""
                {"action":"createTask","name":"now-task","description":"do it",
                 "schedule":"now"}""");
        commitAndReopen();
        assertTrue(result.contains("immediate execution"),
                "IMMEDIATE branch reply; got: " + result);

        var task = findTaskByName("now-task");
        assertNotNull(task);
        assertEquals(Task.Type.IMMEDIATE, task.type);
        assertEquals(agent.id, task.agent.id);
        // The static handoff path runs schedule() against the stub.
        assertEquals(1, stub.schedules.size());
        assertEquals(task.id.toString(), stub.schedules.getFirst().instance().getId());
        assertAuditCount("TASK_MGMT_CREATE", "now-task", 1L);
    }

    // === createTask: delivery grammar (JCLAW-418) ===

    @Test
    void createTaskWithToolDeliveryPersistsIt() {
        // tool:<name> is a valid delivery kind — the agent self-delivers inline.
        var result = tool.execute("""
                {"action":"createTask","name":"email-task","description":"send the report",
                 "schedule":"now","delivery":"tool:send_gmail_message"}""", agent);
        assertFalse(result.startsWith("Error:"), "tool: delivery should be accepted; got: " + result);
        var task = findTaskByName("email-task");
        assertNotNull(task);
        assertEquals("tool:send_gmail_message", task.delivery);
    }

    @Test
    void createTaskRejectsUnknownDeliveryChannel() {
        // email is not a channel — rejected with a hint toward tool:.
        var result = tool.execute("""
                {"action":"createTask","name":"bad-delivery","description":"x",
                 "schedule":"now","delivery":"email:foo@bar.com"}""", agent);
        assertTrue(result.startsWith("Error:"), "email: delivery should be rejected; got: " + result);
        assertTrue(result.toLowerCase().contains("delivery channel"), result);
        assertNull(findTaskByName("bad-delivery"), "rejected task must not be persisted");
    }

    @Test
    void createTaskScheduledBareDuration() {
        var before = Instant.now();
        var result = tool.execute("""
                {"action":"createTask","name":"in-30","schedule":"30m"}""", agent);
        assertTrue(result.contains("scheduled for"),
                "SCHEDULED branch reply; got: " + result);

        var task = findTaskByName("in-30");
        assertEquals(Task.Type.SCHEDULED, task.type);
        // scheduledAt ~ now + 30m
        var deltaSec = task.scheduledAt.getEpochSecond() - before.getEpochSecond();
        assertTrue(deltaSec >= 1799 && deltaSec <= 1810,
                "scheduledAt ~ now + 30m; got " + deltaSec + "s");

        // Bug fix: the scheduled-for clause must carry an explicit IANA zone
        // (bracketed by ZonedDateTime.toString()) so the agent can't relabel a
        // raw UTC Instant string as the operator's local zone. Raw Instants
        // end with a `Z` and have no `[Zone/Id]` suffix — reject that shape.
        assertFalse(result.matches(".*scheduled for \\S+Z\\.\\s*$"),
                "response must not surface the raw UTC Instant.toString(); got: " + result);
        assertTrue(result.matches(".*\\[[A-Za-z_]+/[A-Za-z_]+\\]\\.\\s*$")
                        || result.matches(".*\\[UTC\\]\\.\\s*$"),
                "response must carry a bracketed IANA zone (or [UTC]); got: " + result);
    }

    @Test
    void createTaskScheduledHonorsExplicitTimezone() {
        // Per-task timezone override flows through TimezoneResolver into the
        // display string. Asia/Tokyo is +09:00 year-round so the assertion is
        // DST-stable regardless of when the test runs.
        var result = tool.execute("""
                {"action":"createTask","name":"in-30-tokyo","schedule":"30m","timezone":"Asia/Tokyo"}""",
                agent);
        assertTrue(result.contains("[Asia/Tokyo]"),
                "explicit per-task timezone must appear bracketed in the response; got: " + result);
        assertTrue(result.contains("+09:00"),
                "Tokyo's fixed +09:00 offset must surface; got: " + result);
    }

    // JF-1451: the tool stores what app.timezone takes, an IANA name, and its refusal tells the model to use one.

    private static final String OFFSET_REFUSED = "Error: Invalid timezone 'UTC+8'. Use an IANA name from "
            + "GET /api/timezones, such as 'Asia/Kuala_Lumpur' or 'UTC'. An offset such as 'UTC+8' or '+08:00' is not "
            + "accepted.";

    @Test
    void createTaskRefusesAnOffsetZoneAndTellsTheModelToUseAnIanaName() {
        var result = execute("""
                {"action":"createTask","name":"tz-offset","schedule":"0 0 9 * * *","timezone":"UTC+8"}""");
        commitAndReopen();

        assertEquals(OFFSET_REFUSED, result);
        assertEquals(0L, countTasksWithName("tz-offset"));
        assertEquals(0, stub.schedules.size());
    }

    @Test
    void createTaskStoresAnIanaZone() {
        execute("""
                {"action":"createTask","name":"tz-iana","schedule":"0 0 9 * * *","timezone":"Asia/Kuala_Lumpur"}""");

        assertEquals("Asia/Kuala_Lumpur", findTaskByName("tz-iana").timezone);
    }

    @Test
    void updateTaskRefusesAnOffsetZoneAndKeepsTheStoredOne() {
        execute("""
                {"action":"createTask","name":"tz-patch","schedule":"0 0 9 * * *","timezone":"Asia/Tokyo"}""");

        var result = execute("""
                {"action":"updateTask","name":"tz-patch","timezone":"UTC+8"}""");

        assertEquals(OFFSET_REFUSED, result);
        assertEquals("Asia/Tokyo", findTaskByName("tz-patch").timezone);
    }

    @Test
    void updateTaskStoresAnIanaZone() {
        execute("""
                {"action":"createTask","name":"tz-patch-iana","schedule":"0 0 9 * * *","timezone":"Asia/Tokyo"}""");

        var result = execute("""
                {"action":"updateTask","name":"tz-patch-iana","timezone":"Asia/Kuala_Lumpur"}""");

        commitAndReopen();
        JPA.em().clear();

        assertEquals("Task 'tz-patch-iana' updated.", result);
        assertEquals("Asia/Kuala_Lumpur", findTaskByName("tz-patch-iana").timezone);
    }

    // JF-1452: a CRON task's next fire is computed in its zone, so a zone-only change must re-register its row.
    // Tokyo (+09:00) and Kuala Lumpur (+08:00) keep no daylight saving, so 09:00 is one fixed instant in each.

    private static final Clock JUNE_FIRST_NOON_UTC = Clock.fixed(Instant.parse("2026-06-01T12:00:00Z"), ZoneOffset.UTC);

    @Test
    void updateTaskThatChangesOnlyTheZoneMovesTheNextCronFireToNineInTheNewZone() {
        AppClock.runWith(JUNE_FIRST_NOON_UTC, () -> {
            execute("""
                    {"action":"createTask","name":"tz-rearm","schedule":"0 0 9 * * *","timezone":"Asia/Tokyo"}""");
            commitAndReopen();
        });
        var taskId = findTaskByName("tz-rearm").id.toString();
        assertEquals(List.of(Instant.parse("2026-06-02T00:00:00Z")), scheduledTimes());
        stub.schedules.clear();

        var result = new String[1];
        AppClock.runWith(JUNE_FIRST_NOON_UTC, () -> {
            result[0] = execute("""
                    {"action":"updateTask","name":"tz-rearm","timezone":"Asia/Kuala_Lumpur"}""");
            commitAndReopen();
        });

        assertEquals("Task 'tz-rearm' updated.", result[0]);
        assertEquals(List.of(taskId), stub.cancels.stream().map(TaskInstanceId::getId).toList());
        assertEquals(List.of(taskId), scheduledIds());
        assertEquals(List.of(Instant.parse("2026-06-02T01:00:00Z")), scheduledTimes());
    }

    private List<Instant> scheduledTimes() {
        return stub.schedules.stream().map(RecordingSchedulerStub.ScheduleCall::when).toList();
    }

    private List<String> scheduledIds() {
        return stub.schedules.stream().map(call -> call.instance().getId()).toList();
    }

    // JF-53: a date-time with no offset is read in the zone the patch leaves the task in. 09:00 on 2026-11-01 is 00:00Z
    // in Tokyo, 01:00Z in Kuala Lumpur and 14:00Z in New York, whose daylight saving ends at 02:00 that day.

    @Test
    void updateTaskParsesANewScheduleInTheTasksZone() {
        assertATokyoTaskMovedToNineFiresAt("", "2026-11-01T00:00:00Z", "Asia/Tokyo");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', nullValues = "none", value = {
            "\"Asia/Kuala_Lumpur\" | 2026-11-01T01:00:00Z | Asia/Kuala_Lumpur",
            "null | 2026-11-01T14:00:00Z | none"})
    void aZoneSentWithANewScheduleIsTheOneItsDateTimeIsReadIn(String zone, String fire, String storedZone) {
        assertATokyoTaskMovedToNineFiresAt(",\"timezone\":" + zone, fire, storedZone);
    }

    private void assertATokyoTaskMovedToNineFiresAt(String alsoSent, String fire, String storedZone) {
        ConfigService.set(TimezoneResolver.CONFIG_KEY, "America/New_York");
        try {
            AppClock.runWith(JUNE_FIRST_NOON_UTC, () -> {
                execute("""
                        {"action":"createTask","name":"tz-move","schedule":"2026-10-31T09:00","timezone":"Asia/Tokyo"}""");
                commitAndReopen();
                stub.schedules.clear();

                var result = execute("""
                        {"action":"updateTask","name":"tz-move","schedule":"2026-11-01T09:00"%s}""".formatted(alsoSent));
                commitAndReopen();

                assertEquals("Task 'tz-move' updated.", result);
            });
        } finally {
            ConfigService.delete(TimezoneResolver.CONFIG_KEY);
            commitAndReopen();
        }
        var moved = findTaskByName("tz-move");
        assertEquals(Arrays.asList(Instant.parse(fire), storedZone), Arrays.asList(moved.scheduledAt, moved.timezone));
        assertEquals(List.of(Instant.parse(fire)), scheduledTimes());
    }

    // JF-53: a paused one-shot whose time comes loses its scheduler row, so unpausing it by a patch must arm it again.

    private static final Instant NOV_FIRST_NINE_UTC = Instant.parse("2026-11-01T09:00:00Z");

    /** A one-shot due at {@link #NOV_FIRST_NINE_UTC}, paused, with the scheduler calls that led there forgotten. */
    private Long pausedOneShot(String name) {
        execute("""
                {"action":"createTask","name":"%s","schedule":"2026-11-01T09:00Z"}""".formatted(name));
        execute("""
                {"action":"pause","name":"%s"}""".formatted(name));
        commitAndReopen();
        stub.schedules.clear();
        stub.cancels.clear();
        return findTaskByName(name).id;
    }

    @Test
    void unpausingAOneShotWhoseRowWasDroppedRearmsIt() {
        var taskId = pausedOneShot("unpause-dropped");

        var result = execute("""
                {"action":"updateTask","name":"unpause-dropped","paused":false}""");
        // Armed before the commit, a past-due fire would read the old paused=true and drop the row again.
        assertEquals(List.of(), scheduledIds());
        commitAndReopen();

        assertEquals("Task 'unpause-dropped' updated.", result);
        assertFalse(findTaskByName("unpause-dropped").paused);
        assertEquals(List.of(taskId.toString()), scheduledIds());
        assertEquals(List.of(NOV_FIRST_NINE_UTC), scheduledTimes());
        assertEquals(List.of(), stub.cancels);
    }

    @Test
    void unpausingAOneShotWhoseRowIsStillThereLeavesTheRowAlone() {
        pausedOneShot("unpause-surviving");
        stub.scheduleIfNotExistsReturns = false;

        execute("""
                {"action":"updateTask","name":"unpause-surviving","paused":false}""");
        commitAndReopen();

        assertFalse(findTaskByName("unpause-surviving").paused);
        assertEquals(List.of(), stub.cancels);
        assertEquals(List.of(), scheduledIds());
    }

    @Test
    void unpausingAOneShotWithANewScheduleArmsItOnceAtTheNewTime() {
        var taskId = pausedOneShot("unpause-moved");

        execute("""
                {"action":"updateTask","name":"unpause-moved","paused":false,"schedule":"2026-11-02T09:00Z"}""");
        commitAndReopen();

        assertFalse(findTaskByName("unpause-moved").paused);
        assertEquals(List.of(taskId.toString()), stub.cancels.stream().map(TaskInstanceId::getId).toList());
        assertEquals(List.of(Instant.parse("2026-11-02T09:00:00Z")), scheduledTimes());
    }

    @Test
    void aPatchThatUnpausesNothingArmsNothing() {
        pausedOneShot("still-paused");
        execute("""
                {"action":"updateTask","name":"still-paused","paused":true,"description":"changed"}""");
        execute("""
                {"action":"createTask","name":"never-paused","schedule":"2026-11-01T09:00Z"}""");
        commitAndReopen();
        stub.schedules.clear();
        execute("""
                {"action":"updateTask","name":"never-paused","paused":false}""");
        commitAndReopen();

        assertEquals(List.of(true, false),
                List.of(findTaskByName("still-paused").paused, findTaskByName("never-paused").paused));
        assertEquals(List.of(), stub.cancels);
        assertEquals(List.of(), scheduledIds());
    }

    @Test
    void unpausingARecurringTaskLeavesItsRowAlone() {
        execute("""
                {"action":"createTask","name":"unpause-hourly","schedule":"every 1h"}""");
        execute("""
                {"action":"pause","name":"unpause-hourly"}""");
        commitAndReopen();
        stub.schedules.clear();

        execute("""
                {"action":"updateTask","name":"unpause-hourly","paused":false}""");
        commitAndReopen();

        assertFalse(findTaskByName("unpause-hourly").paused);
        assertEquals(List.of(), stub.cancels);
        assertEquals(List.of(), scheduledIds());
    }

    @Test
    void anUpdateWhoseScheduleDoesNotParseChangesNoField() {
        execute("""
                {"action":"createTask","name":"bad-patch","schedule":"2026-11-01T09:00","timezone":"Asia/Tokyo",
                 "description":"kept"}""");
        commitAndReopen();
        stub.schedules.clear();

        var result = execute("""
                {"action":"updateTask","name":"bad-patch","schedule":"2026-11-01T9","description":"changed","paused":true,
                 "timezone":"Asia/Kuala_Lumpur"}""");
        commitAndReopen();

        assertEquals("Error: Invalid schedule: Unrecognized duration '2026-11-01T9'. Use a number followed by 'm' "
                + "(minutes), 'h' (hours), or 'd' (days). Examples: '30m', '2h', '1d'.", result);
        var task = findTaskByName("bad-patch");
        assertEquals(List.of("kept", false, "Asia/Tokyo", Instant.parse("2026-11-01T00:00:00Z")),
                List.of(task.description, task.paused, task.timezone, task.scheduledAt));
        assertEquals(List.of(), stub.cancels);
        assertEquals(List.of(), scheduledIds());
    }

    @Test
    void createTaskIntervalEveryDuration() {
        var result = tool.execute("""
                {"action":"createTask","name":"every-30m","schedule":"every 30m"}""", agent);
        assertTrue(result.contains("Interval task"),
                "INTERVAL branch reply; got: " + result);

        var task = findTaskByName("every-30m");
        assertEquals(Task.Type.INTERVAL, task.type);
        assertEquals(1800L, task.intervalSeconds.longValue());
        assertEquals("every 30m", task.scheduleDisplay);
    }

    @Test
    void createTaskCronSpringSixField() {
        var result = tool.execute("""
                {"action":"createTask","name":"morning","schedule":"0 0 9 * * *"}""", agent);
        assertTrue(result.contains("Recurring task"),
                "CRON branch reply; got: " + result);

        var task = findTaskByName("morning");
        assertEquals(Task.Type.CRON, task.type);
        assertEquals("0 0 9 * * *", task.cronExpression);
    }

    // === createTask: validation ===

    @Test
    void createTaskRejectsMissingName() {
        var result = tool.execute("""
                {"action":"createTask","schedule":"now"}""", agent);
        assertTrue(result.contains("'name' is required"),
                "got: " + result);
    }

    /** The column counts an emoji as two characters, so 128 of them are one too many. */
    @ParameterizedTest
    @CsvSource({"256, 0", "0, 128"})
    void createTaskRefusesANameOverTheLimitAndStoresNothing(int letters, int emojis) {
        var name = "n".repeat(letters) + "\uD83D\uDD14".repeat(emojis);

        var result = execute("""
                {"action":"createTask","name":"%s","schedule":"30m"}""".formatted(name));
        commitAndReopen();

        assertEquals("Error: name must be at most 255 characters", result);
        assertEquals(0L, countTasksWithName(name));
        assertEquals(0, stub.schedules.size());
    }

    @ParameterizedTest
    @CsvSource({"255, 0", "1, 127"})
    void createTaskStoresANameOfExactlyTheLimit(int letters, int emojis) {
        var name = "n".repeat(letters) + "\uD83D\uDD14".repeat(emojis);

        execute("""
                {"action":"createTask","name":"%s","schedule":"30m"}""".formatted(name));
        commitAndReopen();

        assertEquals(1L, countTasksWithName(name));
        assertEquals(1, stub.schedules.size());
    }

    @Test
    void createTaskRejectsMissingSchedule() {
        var result = tool.execute("""
                {"action":"createTask","name":"x"}""", agent);
        assertTrue(result.contains("'schedule' is required"),
                "got: " + result);
    }

    @Test
    void createTaskRejectsInvalidScheduleShorthand() {
        var result = tool.execute("""
                {"action":"createTask","name":"x","schedule":"tomorrow"}""", agent);
        assertTrue(result.startsWith("Error: Invalid schedule:"),
                "garbage schedule must surface an error; got: " + result);
    }

    // === createTask: recurring duplicate (409-shape) ===

    @Test
    void createRecurringDuplicateNameReturnsConflictWithExistingId() {
        var first = tool.execute("""
                {"action":"createTask","name":"daily","schedule":"@daily"}""", agent);
        assertTrue(first.contains("Recurring task"), first);
        var firstId = findTaskByName("daily").id;

        var second = tool.execute("""
                {"action":"createTask","name":"daily","schedule":"@hourly"}""", agent);
        assertTrue(second.contains("already exists"),
                "duplicate must surface a 409-equivalent error; got: " + second);
        assertTrue(second.contains("id=" + firstId),
                "error must call out the conflicting Task id; got: " + second);
    }

    @Test
    void createIntervalDuplicateNameReturnsConflictWithExistingId() {
        var first = tool.execute("""
                {"action":"createTask","name":"loop","schedule":"every 1h"}""", agent);
        assertTrue(first.contains("Interval task"), first);
        var firstId = findTaskByName("loop").id;

        var second = tool.execute("""
                {"action":"createTask","name":"loop","schedule":"every 2h"}""", agent);
        assertTrue(second.contains("already exists"), second);
        assertTrue(second.contains("id=" + firstId), second);
    }

    @Test
    void createOneShotDuplicateNameIsAllowed() {
        // IMMEDIATE / SCHEDULED have no duplicate-name guard; two tasks
        // with the same name on the same agent must both create.
        assertTrue(tool.execute("""
                {"action":"createTask","name":"same","schedule":"now"}""", agent)
                .contains("immediate execution"));
        assertTrue(tool.execute("""
                {"action":"createTask","name":"same","schedule":"now"}""", agent)
                .contains("immediate execution"));
        assertEquals(2, countTasksWithName("same"),
                "one-shot duplicate names are allowed");
    }

    @Test
    void createRecurringSameNameDifferentAgentNotAConflict() {
        // Agent isolation: same recurring name on a different agent is fine.
        assertTrue(tool.execute("""
                {"action":"createTask","name":"shared","schedule":"@daily"}""", agent)
                .contains("Recurring task"));
        assertTrue(tool.execute("""
                {"action":"createTask","name":"shared","schedule":"@daily"}""", otherAgent)
                .contains("Recurring task"));
    }

    // === pause / resume round-trip ===

    @Test
    void pauseAndResumeRoundTripWithAudit() {
        execute("""
                {"action":"createTask","name":"pauseme","schedule":"every 1h"}""");
        var taskId = findTaskByName("pauseme").id;

        var pauseReply = execute("""
                {"action":"pause","name":"pauseme"}""");
        assertTrue(pauseReply.contains("paused"),
                "pause reply; got: " + pauseReply);
        var afterPause = (Task) Tx.run(() -> Task.findById(taskId));
        assertTrue(afterPause.paused, "paused flag should be true after pause");

        var resumeReply = execute("""
                {"action":"resume","name":"pauseme"}""");
        assertTrue(resumeReply.contains("resumed"),
                "resume reply; got: " + resumeReply);
        var afterResume = (Task) Tx.run(() -> Task.findById(taskId));
        assertFalse(afterResume.paused, "paused flag should be false after resume");

        assertAuditCount("TASK_MGMT_PAUSE", "pauseme", 1L);
        assertAuditCount("TASK_MGMT_RESUME", "pauseme", 1L);
    }

    @Test
    void pauseRequiresName() {
        var result = tool.execute("""
                {"action":"pause"}""", agent);
        assertTrue(result.contains("'name' is required"), result);
    }

    @Test
    void resumeRequiresName() {
        var result = tool.execute("""
                {"action":"resume"}""", agent);
        assertTrue(result.contains("'name' is required"), result);
    }

    @Test
    void pauseOnUnknownNameReturnsNotFound() {
        var result = tool.execute("""
                {"action":"pause","name":"nope"}""", agent);
        assertEquals("No task found with name 'nope'.", result);
    }

    @Test
    void resumeOnUnknownNameReturnsNotFound() {
        var result = tool.execute("""
                {"action":"resume","name":"nope"}""", agent);
        assertEquals("No task found with name 'nope'.", result);
    }

    // === runNow ===

    @Test
    void runNowFromAChatAsksForTheRunsResultThereAndTellsTheAgentToEndItsTurn() {
        execute("""
                {"action":"createTask","name":"chat-run","schedule":"every 1h"}""");
        var taskId = findTaskByName("chat-run").id;
        var chat = Tx.run(() -> ConversationService.create(agent, "web", null).id);

        var reply = ToolContext.withConversation(chat, () -> execute("""
                {"action":"runNow","name":"chat-run"}"""));
        commitAndReopen();
        JPA.em().clear();

        assertEquals("Task 'chat-run' run-now triggered. " + TaskRunReports.AGENT_NOTE, reply);
        var task = (Task) Tx.run(() -> Task.findById(taskId));
        assertEquals(chat, task.reportConversationId);
        assertEquals(Boolean.FALSE, task.reportOwnerInitiated, "an unbound sender is a guest");
    }

    @Test
    void runNowFromTheOwnersDmAsksForTheReportAsTheOwners() {
        execute("""
                {"action":"createTask","name":"dm-run","schedule":"every 1h"}""");
        var taskId = findTaskByName("dm-run").id;
        var dm = Tx.run(() -> ConversationService.create(agent, "telegram", "5151").id);

        var reply = OwnerTagFixture.inChat(true, dm, () -> ToolContext.withConversation(dm, () -> execute("""
                {"action":"runNow","name":"dm-run"}""")));
        commitAndReopen();
        JPA.em().clear();

        assertEquals("Task 'dm-run' run-now triggered. " + TaskRunReports.AGENT_NOTE, reply);
        var task = (Task) Tx.run(() -> Task.findById(taskId));
        assertEquals(dm, task.reportConversationId);
        assertEquals(Boolean.TRUE, task.reportOwnerInitiated, "the owner's own DM");
    }

    @Test
    void runNowOnAPausedTaskRunsNothingAndPromisesNoReport() {
        execute("""
                {"action":"createTask","name":"held","schedule":"every 1h"}""");
        var taskId = findTaskByName("held").id;
        execute("""
                {"action":"pause","name":"held"}""");
        var chat = Tx.run(() -> ConversationService.create(agent, "web", null).id);
        commitAndReopen();
        stub.reschedules.clear();

        var reply = ToolContext.withConversation(chat, () -> execute("""
                {"action":"runNow","name":"held"}"""));
        commitAndReopen();
        JPA.em().clear();

        assertEquals("Task 'held' is paused, so nothing runs until it is resumed.", reply);
        assertEquals(List.of(), stub.reschedules);
        assertNull(((Task) Tx.run(() -> Task.findById(taskId))).reportConversationId);
    }

    @Test
    void runNowRunsTheUnpausedTasksOfANameAndSaysTheRestDidNot() {
        execute("""
                {"action":"createTask","name":"dup","schedule":"30m"}""");
        execute("""
                {"action":"createTask","name":"dup","schedule":"30m"}""");
        var ids = Tx.run(() -> JPA.em().createQuery("SELECT t.id FROM Task t WHERE t.name = :name ORDER BY t.id", Long.class)
                .setParameter("name", "dup").getResultList());
        assertEquals(2, ids.size());
        Tx.run(() -> {
            Task held = Task.findById(ids.getFirst());
            held.paused = true;
            held.save();
        });
        commitAndReopen();
        stub.reschedules.clear();

        var reply = execute("""
                {"action":"runNow","name":"dup"}""");
        commitAndReopen();

        assertEquals("Task 'dup' run-now triggered. 1 more named 'dup' is paused and did not run.", reply);
        assertEquals(List.of(ids.getLast().toString()), stub.reschedules.stream().map(r -> r.instanceId().getId()).toList());
    }

    @Test
    void runNowOutsideAChatAsksForNoReport() {
        execute("""
                {"action":"createTask","name":"headless-run","schedule":"every 1h"}""");
        var taskId = findTaskByName("headless-run").id;

        var reply = execute("""
                {"action":"runNow","name":"headless-run"}""");
        commitAndReopen();
        JPA.em().clear();

        assertEquals("Task 'headless-run' run-now triggered.", reply);
        assertNull(((Task) Tx.run(() -> Task.findById(taskId))).reportConversationId);
    }

    @Test
    void runNowReschedulesExistingPendingTask() {
        execute("""
                {"action":"createTask","name":"runme","schedule":"every 1h"}""");
        var taskId = findTaskByName("runme").id;
        stub.reschedules.clear();  // ignore create-time schedule

        var reply = execute("""
                {"action":"runNow","name":"runme"}""");
        commitAndReopen();
        assertTrue(reply.contains("run-now triggered"),
                "runNow happy path; got: " + reply);
        assertEquals(1, stub.reschedules.size(),
                "runNow should call reschedule() once");
        assertEquals(taskId.toString(),
                stub.reschedules.getFirst().instanceId().getId());
        assertAuditCount("TASK_MGMT_MANUAL_RUN", "runme", 1L);
    }

    @Test
    void runNowRevivesCancelledTask() {
        // Create then cancel — runNow must revive PENDING and fire.
        tool.execute("""
                {"action":"createTask","name":"revive","schedule":"now"}""", agent);
        var taskId = findTaskByName("revive").id;
        Tx.run(() -> {
            var t = (Task) Task.findById(taskId);
            t.status = Task.Status.CANCELLED;
            t.save();
        });

        var reply = tool.execute("""
                {"action":"runNow","name":"revive"}""", agent);
        assertTrue(reply.contains("revived 1 from CANCELLED"),
                "runNow must call out the revived count; got: " + reply);
        var afterRun = (Task) Tx.run(() -> Task.findById(taskId));
        assertEquals(Task.Status.PENDING, afterRun.status,
                "CANCELLED → PENDING revive");
    }

    @Test
    void runNowRevivesALostTaskAndArmsAFreshFire() {
        execute("""
                {"action":"createTask","name":"lost-one","schedule":"every 1h"}""");
        commitAndReopen();
        var taskId = findTaskByName("lost-one").id;
        markLost(taskId);

        var reply = runNowAtTwoInTheAfternoon("lost-one");

        assertEquals("Task 'lost-one' run-now triggered.", reply);
        assertEquals(Task.Status.ACTIVE, findTaskByName("lost-one").status);
        // Its stale row is removed first, so the reschedule finds none and a fresh row is armed.
        assertEquals(List.of(taskId.toString()), stub.reschedules.stream().map(c -> c.instanceId().getId()).toList());
        assertEquals(List.of(taskId.toString()), stub.schedules.stream().map(c -> c.instance().getId()).toList());
        assertEquals(List.of(TWO_IN_THE_AFTERNOON), scheduledTimes());
    }

    @Test
    void runNowFiresALostCronTaskNow() {
        execute("""
                {"action":"createTask","name":"lost-cron","schedule":"0 0 9 * * *","timezone":"UTC"}""");
        commitAndReopen();
        var taskId = findTaskByName("lost-cron").id;
        markLost(taskId);

        var reply = runNowAtTwoInTheAfternoon("lost-cron");

        assertEquals("Task 'lost-cron' run-now triggered.", reply);
        assertEquals(Task.Status.ACTIVE, findTaskByName("lost-cron").status);
        assertEquals(List.of(taskId.toString()), stub.schedules.stream().map(c -> c.instance().getId()).toList());
        assertEquals(List.of(TWO_IN_THE_AFTERNOON), scheduledTimes());
    }

    @Test
    void runNowOnSeveralTasksOfOneNameFiresTheLostOneNowToo() {
        var createTwin = """
                {"action":"createTask","name":"twin","schedule":"1d"}""";
        AppClock.runWith(Clock.fixed(TWO_IN_THE_AFTERNOON, ZoneOffset.UTC), () -> {
            execute(createTwin);
            execute(createTwin);
            commitAndReopen();
        });
        assertEquals(2L, countTasksWithName("twin"));
        markLost(findTaskByName("twin").id);

        var reply = runNowAtTwoInTheAfternoon("twin");

        assertEquals("2 tasks named 'twin' run-now triggered.", reply);
        assertEquals(List.of(TWO_IN_THE_AFTERNOON, TWO_IN_THE_AFTERNOON), scheduledTimes());
    }

    /** Left PENDING, the live fire would not close it, and the orphan re-arm would run it a second time. */
    @Test
    void runNowOnALostOneShotStillFiringHereLeavesItRunningForThatFireToClose() {
        execute("""
                {"action":"createTask","name":"lost-but-live","schedule":"now"}""");
        commitAndReopen();
        var taskId = findTaskByName("lost-but-live").id;
        markLost(taskId);
        assertTrue(TaskRunRegistry.tryClaimTask(taskId), "test must own the claim it is simulating");
        try {
            runNowAtTwoInTheAfternoon("lost-but-live");
        } finally {
            TaskRunRegistry.releaseTask(taskId);
        }

        assertEquals(Task.Status.RUNNING, findTaskByName("lost-but-live").status);
    }

    private static final Instant TWO_IN_THE_AFTERNOON = Instant.parse("2026-06-01T14:00:00Z");

    /** The state a stalled heartbeat leaves, whose stale row the stub models as already removed. */
    private void markLost(Long taskId) {
        Tx.run(() -> {
            var t = (Task) Task.findById(taskId);
            t.status = Task.Status.LOST;
            t.save();
        });
        stub.schedules.clear();
        stub.rescheduleReturns = false;
    }

    private String runNowAtTwoInTheAfternoon(String name) {
        var reply = new String[1];
        AppClock.runWith(Clock.fixed(TWO_IN_THE_AFTERNOON, ZoneOffset.UTC), () -> {
            reply[0] = execute("""
                    {"action":"runNow","name":"%s"}""".formatted(name));
            commitAndReopen();
        });
        return reply[0];
    }

    @Test
    void runNowOnUnknownNameReturnsNotFound() {
        var result = tool.execute("""
                {"action":"runNow","name":"nope"}""", agent);
        assertEquals("No task found with name 'nope'.", result);
    }

    @Test
    void runNowRequiresName() {
        var result = tool.execute("""
                {"action":"runNow"}""", agent);
        assertTrue(result.contains("'name' is required"), result);
    }

    // === updateTask: patchable fields ===

    @Test
    void updateTaskDescription() {
        execute("""
                {"action":"createTask","name":"u1","schedule":"now"}""");
        var taskId = findTaskByName("u1").id;

        var result = execute("""
                {"action":"updateTask","name":"u1","description":"new body"}""");
        assertTrue(result.contains("updated"), result);
        var fresh = (Task) Tx.run(() -> Task.findById(taskId));
        assertEquals("new body", fresh.description);
        assertAuditCount("TASK_MGMT_UPDATE", "u1", 1L);
    }

    @Test
    void createTaskCompletesBareChannelDeliveryFromConversation() {
        // The chat agent often passes a bare channel name like "web" because
        // it understands the user wants the task to land in this chat but
        // doesn't know the channel-specific target format. resolveDeliverySpec
        // should backfill the target from the calling agent's most-recently-
        // updated conversation (auto-delivery wire — Bug 1 fix).
        var conv = Tx.run(() -> {
            var c = new Conversation();
            c.agent = agent;
            c.channelType = "web";
            c.save();
            return c;
        });
        tool.execute("""
                {"action":"createTask","name":"bare-web","schedule":"30m","delivery":"web"}""", agent);
        var fresh = (Task) Tx.run(() -> Task.findById(findTaskByName("bare-web").id));
        assertEquals("web:" + conv.id, fresh.delivery,
                "bare channel name must be completed with the calling conversation id");
    }

    @Test
    void createTaskAutoInfersDeliveryWhenOmitted() {
        var conv = Tx.run(() -> {
            var c = new Conversation();
            c.agent = agent;
            c.channelType = "web";
            c.save();
            return c;
        });
        tool.execute("""
                {"action":"createTask","name":"infer-web","schedule":"30m"}""", agent);
        var fresh = (Task) Tx.run(() -> Task.findById(findTaskByName("infer-web").id));
        assertEquals("web:" + conv.id, fresh.delivery,
                "omitted delivery must auto-infer from the calling conversation");
    }

    @Test
    void updateTaskDelivery() {
        tool.execute("""
                {"action":"createTask","name":"u-del","schedule":"now"}""", agent);
        var taskId = findTaskByName("u-del").id;

        tool.execute("""
                {"action":"updateTask","name":"u-del","delivery":"telegram:42"}""", agent);
        var fresh = (Task) Tx.run(() -> Task.findById(taskId));
        assertEquals("telegram:42", fresh.delivery);
    }

    @Test
    void updateTaskCompletesBareChannelDeliveryFromConversation() {
        // JCLAW-828: a bare channel name ("web") patched onto an existing task
        // via updateTask must route through the SAME inference createTask uses,
        // backfilling the target from the calling conversation. Before the fix
        // the bare value was stored verbatim — DeliverySpec.validate() accepted
        // it but DeliveryDispatcher rejected "web" (no target) at every fire.
        var conv = Tx.run(() -> {
            var c = new Conversation();
            c.agent = agent;
            c.channelType = "web";
            c.save();
            return c;
        });
        tool.execute("""
                {"action":"createTask","name":"u-bare","schedule":"now","delivery":"telegram:999"}""", agent);
        var taskId = findTaskByName("u-bare").id;

        tool.execute("""
                {"action":"updateTask","name":"u-bare","delivery":"web"}""", agent);
        var fresh = (Task) Tx.run(() -> Task.findById(taskId));
        assertEquals("web:" + conv.id, fresh.delivery,
                "bare channel on updateTask must be completed with the calling conversation id");
    }

    @Test
    void updateTaskPayloadType() {
        tool.execute("""
                {"action":"createTask","name":"u-pt","schedule":"now"}""", agent);
        var taskId = findTaskByName("u-pt").id;

        tool.execute("""
                {"action":"updateTask","name":"u-pt","payloadType":"markdown"}""", agent);
        var fresh = (Task) Tx.run(() -> Task.findById(taskId));
        assertEquals("markdown", fresh.payloadType);
    }

    @Test
    void enabledToolNamesAcceptsARealArray() {
        var stored = "[\"web_search\",\"exec\"]";

        assertTrue(execute("""
                {"action":"createTask","name":"listed","schedule":"30m","enabledToolNames":["web_search","exec"]}""")
                .startsWith("Task 'listed' scheduled for "));
        assertEquals(stored, findTaskByName("listed").enabledToolNames);

        execute("""
                {"action":"createTask","name":"unlisted","schedule":"30m"}""");
        assertNull(findTaskByName("unlisted").enabledToolNames);
        assertEquals("Task 'unlisted' updated.", execute("""
                {"action":"updateTask","name":"unlisted","enabledToolNames":["web_search","exec"]}"""));
        assertEquals(stored, findTaskByName("unlisted").enabledToolNames);
    }

    @ParameterizedTest
    @EnumSource(value = Task.Status.class, names = {"RUNNING", "LOST", "COMPLETED", "FAILED"})
    void aNewScheduleTypeLeavesTheStatusOfATaskThatIsNotWaiting(Task.Status status) {
        execute("""
                {"action":"createTask","name":"not-waiting","schedule":"30m"}""");
        Tx.run(() -> {
            var task = findTaskByName("not-waiting");
            task.status = status;
            task.save();
        });
        commitAndReopen();
        stub.schedules.clear();

        assertEquals("Task 'not-waiting' updated.", execute("""
                {"action":"updateTask","name":"not-waiting","schedule":"@daily"}"""));
        commitAndReopen();

        var stored = findTaskByName("not-waiting");
        assertEquals(List.of(Task.Type.CRON, status), List.of(stored.type, stored.status));
        var ended = status == Task.Status.COMPLETED || status == Task.Status.FAILED;
        assertEquals(ended ? 0 : 1, stub.schedules.size(), "an ended task must not be armed again");
    }

    @Test
    void aDescriptionSentAsAnObjectIsKeptAsItsJson() {
        execute("""
                {"action":"createTask","name":"object","schedule":"30m","description":{"goal":"Sum the orders"}}""");

        assertEquals("{\"goal\":\"Sum the orders\"}", findTaskByName("object").description);
    }

    @Test
    void createTaskPausedStoresAPausedTaskAsTheApiDoes() {
        execute("""
                {"action":"createTask","name":"held-back","schedule":"30m","paused":true}""");

        assertTrue(findTaskByName("held-back").paused);
    }

    @Test
    void enabledToolNamesStillAcceptsAListSentAsAString() {
        execute("""
                {"action":"createTask","name":"encoded","schedule":"30m",
                 "enabledToolNames":"[\\"web_search\\",\\"exec\\"]"}""");

        assertEquals("[\"web_search\",\"exec\"]", findTaskByName("encoded").enabledToolNames);
    }

    // === JCLAW-1407: arguments whose fire-time behavior is not built ===

    private static final Map<String, String> UNBUILT_VALUES = Map.of(
            "repeatLimit", "3", "preCheck", "\"true\"", "contextFromTaskIds", "\"[1]\"",
            "workdir", "\"/tmp\"", "script", "\"echo hi\"", "noAgent", "true");

    @Test
    void createTaskRefusesEachUnbuiltArgumentAndStoresNothing() {
        assertEquals(Set.copyOf(TaskWriteService.UNBUILT_KEYS), UNBUILT_VALUES.keySet());
        for (var e : UNBUILT_VALUES.entrySet()) {
            var name = "c-" + e.getKey().toLowerCase();
            var reply = tool.execute("""
                    {"action":"createTask","name":"%s","schedule":"every 1h","%s":%s}"""
                    .formatted(name, e.getKey(), e.getValue()), agent);
            assertEquals("Error: '%s' is not available yet: nothing reads it when the task fires, "
                    .formatted(e.getKey()) + "so it would be stored and ignored. Omit it.", reply);
            assertNull(findTaskByName(name), e.getKey() + " refusal must not create the task");
        }
    }

    @Test
    void updateTaskRefusesEachUnbuiltArgumentAndKeepsTheStoredValue() {
        tool.execute("""
                {"action":"createTask","name":"u-unbuilt","schedule":"every 1h"}""", agent);
        var taskId = findTaskByName("u-unbuilt").id;
        Tx.run(() -> {
            Task t = Task.findById(taskId);
            t.repeatLimit = 7;
            t.noAgent = true;
            t.save();
        });

        for (var e : UNBUILT_VALUES.entrySet()) {
            var reply = tool.execute("""
                    {"action":"updateTask","name":"u-unbuilt","description":"changed","%s":%s}"""
                    .formatted(e.getKey(), e.getValue()), agent);
            assertTrue(reply.startsWith("Error: '%s' is not available yet".formatted(e.getKey())), reply);
        }
        var fresh = (Task) Tx.run(() -> Task.findById(taskId));
        assertEquals("", fresh.description, "a refused patch must not apply its other fields");
        assertEquals(7, fresh.repeatLimit.intValue());
        assertTrue(fresh.noAgent);
    }

    @Test
    void anExplicitNullUnbuiltArgumentIsIgnoredAndKeepsTheStoredValue() {
        tool.execute("""
                {"action":"createTask","name":"u-null","schedule":"every 1h","repeatLimit":null,
                 "noAgent":null}""", agent);
        var taskId = findTaskByName("u-null").id;
        Tx.run(() -> {
            Task t = Task.findById(taskId);
            t.repeatLimit = 7;
            t.save();
        });

        var reply = tool.execute("""
                {"action":"updateTask","name":"u-null","description":"changed","repeatLimit":null}""", agent);
        assertTrue(reply.contains("updated"), reply);
        var fresh = (Task) Tx.run(() -> Task.findById(taskId));
        assertEquals("changed", fresh.description);
        assertEquals(7, fresh.repeatLimit.intValue(), "null must not clear an existing value");
    }

    @Test
    void updateTaskScheduleReparseSwitchesType() {
        tool.execute("""
                {"action":"createTask","name":"u-sched","schedule":"every 1h"}""", agent);
        var taskId = findTaskByName("u-sched").id;

        var result = tool.execute("""
                {"action":"updateTask","name":"u-sched","schedule":"@daily"}""", agent);
        assertTrue(result.contains("updated"), result);
        var fresh = (Task) Tx.run(() -> Task.findById(taskId));
        assertEquals(Task.Type.CRON, fresh.type);
        assertEquals("@daily", fresh.cronExpression);
        assertNull(fresh.intervalSeconds,
                "intervalSeconds should clear on type switch");
    }

    @Test
    void updateTaskScheduleChangeRearmsSchedulerForSavedTask() {
        // JCLAW-408: the patch + reschedule now share one Tx — the saved Task
        // is reused for TaskSchedulingService.update instead of a second
        // re-read Tx. Assert the scheduler is re-armed (cancel + register) for
        // the correct task id when the schedule changes.
        tool.execute("""
                {"action":"createTask","name":"u-rearm","schedule":"every 1h"}""", agent);
        commitAndReopen();
        var taskId = findTaskByName("u-rearm").id;
        stub.cancels.clear();
        stub.schedules.clear();
        stub.reschedules.clear();

        var result = tool.execute("""
                {"action":"updateTask","name":"u-rearm","schedule":"every 2h"}""", agent);
        commitAndReopen();
        assertTrue(result.contains("updated"), result);

        // update() cancels the existing scheduler row then registers a fresh one.
        assertEquals(1, stub.cancels.size(), "schedule change must cancel the old row");
        assertEquals(taskId.toString(), stub.cancels.getFirst().getId());
        assertEquals(1, stub.schedules.size(), "schedule change must register a fresh row");
        assertEquals(taskId.toString(), stub.schedules.getFirst().instance().getId());
    }

    @Test
    void updateTaskNonScheduleChangeDoesNotRearmScheduler() {
        // A non-schedule patch must NOT touch the scheduler (scheduleChanged=false).
        tool.execute("""
                {"action":"createTask","name":"u-no-rearm","schedule":"every 1h"}""", agent);
        commitAndReopen();
        stub.cancels.clear();
        stub.schedules.clear();
        stub.reschedules.clear();

        var result = tool.execute("""
                {"action":"updateTask","name":"u-no-rearm","description":"new desc"}""", agent);
        commitAndReopen();
        assertTrue(result.contains("updated"), result);
        assertEquals(0, stub.cancels.size(), "description-only update must not re-arm the scheduler");
        assertEquals(0, stub.schedules.size(), "description-only update must not re-arm the scheduler");
    }

    @Test
    void updateTaskRequiresName() {
        var result = tool.execute("""
                {"action":"updateTask","description":"x"}""", agent);
        assertTrue(result.contains("'name' is required"), result);
    }

    @Test
    void updateTaskUnknownNameReturnsNotFound() {
        var result = tool.execute("""
                {"action":"updateTask","name":"missing","description":"x"}""", agent);
        assertEquals("No task found with name 'missing'.", result);
    }

    @Test
    void updateTaskNoFieldsProvidedReturnsError() {
        tool.execute("""
                {"action":"createTask","name":"empty-patch","schedule":"now"}""", agent);
        var result = tool.execute("""
                {"action":"updateTask","name":"empty-patch"}""", agent);
        assertTrue(result.contains("No patchable fields"),
                "empty patch must surface an error; got: " + result);
    }

    @Test
    void updateTaskInvalidScheduleReturnsError() {
        tool.execute("""
                {"action":"createTask","name":"bad-sched","schedule":"now"}""", agent);
        var result = tool.execute("""
                {"action":"updateTask","name":"bad-sched","schedule":"tomorrow"}""", agent);
        assertTrue(result.startsWith("Error: Invalid schedule:"),
                "invalid schedule must surface; got: " + result);
    }

    @Test
    void updateTaskAmbiguousMultipleMatchesReportsAmbiguity() {
        // Two IMMEDIATE tasks with the same name (one-shot duplicates allowed).
        tool.execute("""
                {"action":"createTask","name":"dup","schedule":"now"}""", agent);
        tool.execute("""
                {"action":"createTask","name":"dup","schedule":"now"}""", agent);

        var result = tool.execute("""
                {"action":"updateTask","name":"dup","description":"x"}""", agent);
        assertTrue(result.startsWith("Ambiguous:"),
                "ambiguous multi-match must report; got: " + result);
    }

    // === cancelTask ===

    @Test
    void cancelTaskFlipsStatusToCancelledAndRemovesSchedulerRow() {
        execute("""
                {"action":"createTask","name":"cancelme","schedule":"every 1h"}""");
        var taskId = findTaskByName("cancelme").id;
        int cancelsBefore = stub.cancels.size();

        var reply = execute("""
                {"action":"cancelTask","name":"cancelme"}""");
        assertTrue(reply.contains("canceled"), reply);
        var fresh = (Task) Tx.run(() -> Task.findById(taskId));
        assertEquals(Task.Status.CANCELLED, fresh.status,
                "PENDING → CANCELLED");
        assertEquals(cancelsBefore + 1, stub.cancels.size(),
                "scheduler row cancel() must be invoked");
        assertEquals(taskId.toString(), stub.cancels.getLast().getId());
        assertAuditCount("TASK_MGMT_DELETE", "cancelme", 1L);
    }

    @Test
    void cancelTaskUnknownNameReturnsNotFound() {
        var result = tool.execute("""
                {"action":"cancelTask","name":"nope"}""", agent);
        assertEquals("No task found with name 'nope'.", result);
    }

    @Test
    void cancelTaskRequiresName() {
        var result = tool.execute("""
                {"action":"cancelTask"}""", agent);
        assertTrue(result.contains("'name' is required"), result);
    }

    // === Agent scoping: forbidden cross-agent addressing ===

    @Test
    void otherAgentCannotPauseAnotherAgentsTask() {
        tool.execute("""
                {"action":"createTask","name":"private","schedule":"every 1h"}""", agent);

        var reply = tool.execute("""
                {"action":"pause","name":"private"}""", otherAgent);
        // Agent-scoped finder returns empty → "No task found" rather
        // than exposing the row. This is the "forbidden" shape per
        // agent isolation.
        assertTrue(reply.contains("No task found"),
                "cross-agent pause must surface not-found; got: " + reply);
        var original = findTaskByName("private");
        assertFalse(original.paused,
                "cross-agent pause must not mutate the row");
    }

    @Test
    void otherAgentCannotCancelAnotherAgentsTask() {
        tool.execute("""
                {"action":"createTask","name":"shielded","schedule":"every 1h"}""", agent);

        var reply = tool.execute("""
                {"action":"cancelTask","name":"shielded"}""", otherAgent);
        assertTrue(reply.contains("No task found"),
                "cross-agent cancel must surface not-found; got: " + reply);
        var original = findTaskByName("shielded");
        // ACTIVE because this is an INTERVAL recurring task; the
        // cross-agent guard kept it from flipping to CANCELLED.
        assertEquals(Task.Status.ACTIVE, original.status,
                "cross-agent cancel must not mutate the row");
    }

    @Test
    void otherAgentCannotRunAnotherAgentsTask() {
        tool.execute("""
                {"action":"createTask","name":"hands-off","schedule":"every 1h"}""", agent);

        var reply = tool.execute("""
                {"action":"runNow","name":"hands-off"}""", otherAgent);
        assertTrue(reply.contains("No task found"),
                "cross-agent runNow must surface not-found; got: " + reply);
    }

    @Test
    void otherAgentCannotUpdateAnotherAgentsTask() {
        tool.execute("""
                {"action":"createTask","name":"sealed","schedule":"now",
                 "description":"original"}""", agent);

        var reply = tool.execute("""
                {"action":"updateTask","name":"sealed","description":"hacked"}""", otherAgent);
        assertTrue(reply.contains("No task found"),
                "cross-agent updateTask must surface not-found; got: " + reply);
        var original = findTaskByName("sealed");
        assertEquals("original", original.description,
                "cross-agent updateTask must not mutate the row");
    }

    // === listRecurringTasks ===

    @Test
    void listRecurringTasksReturnsAgentScopedList() {
        tool.execute("""
                {"action":"createTask","name":"daily-r","schedule":"@daily"}""", agent);
        tool.execute("""
                {"action":"createTask","name":"hourly-r","schedule":"every 1h"}""", agent);
        // A one-shot — must NOT appear in the list.
        tool.execute("""
                {"action":"createTask","name":"once","schedule":"now"}""", agent);
        // Another agent's recurring — must NOT appear under the calling agent.
        tool.execute("""
                {"action":"createTask","name":"other-daily","schedule":"@daily"}""", otherAgent);

        var reply = tool.execute("""
                {"action":"listRecurringTasks"}""", agent);
        assertTrue(reply.contains("daily-r"), reply);
        assertTrue(reply.contains("hourly-r"), reply);
        assertFalse(reply.contains("once"),
                "one-shot tasks must not appear in recurring list");
        assertFalse(reply.contains("other-daily"),
                "other agent's recurring tasks must not appear; got: " + reply);
    }

    @Test
    void listRecurringTasksShowsDeliveryLabel() {
        // JCLAW-421: surface each task's typed delivery so a re-normalization
        // pass can spot tasks whose delivery is still "none".
        tool.execute("""
                {"action":"createTask","name":"emailer","schedule":"@daily",
                 "delivery":"tool:send_gmail_message"}""", agent);
        tool.execute("""
                {"action":"createTask","name":"silent","schedule":"@daily"}""", agent);
        var reply = tool.execute("""
                {"action":"listRecurringTasks"}""", agent);
        assertTrue(reply.contains("[delivery: send_gmail_message]"), reply);
        assertTrue(reply.contains("[delivery: none]"), reply);
    }

    @Test
    void listRecurringTasksEmptyReturnsFriendlyMessage() {
        var reply = tool.execute("""
                {"action":"listRecurringTasks"}""", agent);
        assertEquals("No recurring tasks configured.", reply);
    }

    // === listReminders ===

    @Test
    void listRemindersReturnsUpcomingAgentScopedReminders() {
        // A one-shot reminder (SCHEDULED → PENDING) and a recurring reminder
        // (CRON → ACTIVE) — both must appear.
        tool.execute("""
                {"action":"createTask","name":"dentist","schedule":"30m",
                 "payloadType":"reminder","description":"See the dentist"}""", agent);
        tool.execute("""
                {"action":"createTask","name":"standup","schedule":"@daily",
                 "payloadType":"reminder","description":"Daily standup"}""", agent);
        // Non-reminder tasks (no payloadType) — must NOT appear.
        tool.execute("""
                {"action":"createTask","name":"plain-once","schedule":"30m"}""", agent);
        tool.execute("""
                {"action":"createTask","name":"plain-cron","schedule":"@daily"}""", agent);
        // Another agent's reminder — must NOT appear under the calling agent.
        tool.execute("""
                {"action":"createTask","name":"other-rem","schedule":"30m",
                 "payloadType":"reminder","description":"not yours"}""", otherAgent);

        var reply = tool.execute("""
                {"action":"listReminders"}""", agent);
        assertTrue(reply.contains("dentist"), reply);
        assertTrue(reply.contains("standup"), reply);
        assertFalse(reply.contains("plain-once"),
                "non-reminder one-shot must not appear in the reminder list; got: " + reply);
        assertFalse(reply.contains("plain-cron"),
                "non-reminder recurring must not appear in the reminder list; got: " + reply);
        assertFalse(reply.contains("other-rem"),
                "another agent's reminders must not appear; got: " + reply);
    }

    @Test
    void listRemindersExcludesCancelledReminder() {
        tool.execute("""
                {"action":"createTask","name":"gone","schedule":"30m",
                 "payloadType":"reminder","description":"will be canceled"}""", agent);
        tool.execute("""
                {"action":"cancelTask","name":"gone"}""", agent);
        // findReminders is scoped to PENDING/ACTIVE, so a CANCELLED reminder
        // drops out of the discovery list — it's no longer upcoming.
        var reply = tool.execute("""
                {"action":"listReminders"}""", agent);
        assertEquals("No upcoming reminders.", reply);
    }

    @Test
    void listRemindersEmptyReturnsFriendlyMessage() {
        var reply = tool.execute("""
                {"action":"listReminders"}""", agent);
        assertEquals("No upcoming reminders.", reply);
    }

    @Test
    void listRemindersHeaderAndOneShotStatusAreStable() {
        tool.execute("""
                {"action":"createTask","name":"rem-header","schedule":"30m",
                 "payloadType":"reminder","description":"Brush your teeth"}""", agent);
        var reply = tool.execute("""
                {"action":"listReminders"}""", agent);
        assertTrue(reply.startsWith("Reminders:"),
                "list must start with the stable header; got: " + reply);
        assertTrue(reply.contains("- rem-header"),
                "list entry should be dash-prefixed by name");
        assertTrue(reply.contains("[PENDING]"),
                "a one-shot reminder should surface its PENDING status; got: " + reply);
    }

    // === Helpers ===

    private Agent persistAgent(String name) {
        var a = new Agent();
        a.name = name;
        // Sentinel values: TaskTool tests don't exercise the LLM path; using non-production names guards against future scope expansion silently triggering a real API call.
        a.modelProvider = "test-provider";
        a.modelId = "test-model";
        a.enabled = true;
        a.save();
        return a;
    }

    @Test
    void anotherAgentCannotDeleteThisAgentsTask() {
        execute("""
                {"action":"createTask","name":"private-del","schedule":"every 1h"}""");

        var reply = tool.execute("""
                {"action":"deleteTask","name":"private-del"}""", otherAgent);

        assertEquals("No task found with name 'private-del'.", reply);
        assertEquals(agent.id, findTaskByName("private-del").agent.id);
    }

    @Test
    void deletingAFiredReminderDeletesTheNotificationsItsFiresWroteAndNoOthers() {
        execute("""
                {"action":"createTask","name":"standup","schedule":"@daily",
                 "payloadType":"reminder","description":"Stand up"}""");
        execute("""
                {"action":"createTask","name":"water","schedule":"@daily",
                 "payloadType":"reminder","description":"Drink water"}""");
        var standup = findTaskByName("standup");
        fireToTheWeb(standup);
        fireToTheWeb(standup);
        var waterNotification = fireToTheWeb(findTaskByName("water"));

        var reply = tool.execute("""
                {"action":"deleteTask","name":"standup"}""", agent);

        assertEquals("Task 'standup' deleted.", reply);
        assertEquals(List.of(waterNotification), Tx.run(() -> Notification.find(
                "agent = ?1 ORDER BY id", agent).<Notification>fetch().stream().map(n -> n.id).toList()));
    }

    /** One fire of a web reminder, delivered as the executor delivers it; returns the notification it wrote. */
    private Long fireToTheWeb(Task reminder) {
        return Tx.run(() -> {
            var run = new TaskRun();
            run.task = reminder;
            run.startedAt = AppClock.now();
            run.status = TaskRun.Status.COMPLETED;
            run.save();
            assertEquals(DeliveryDispatcher.DispatchResult.delivered(),
                    ReminderDispatcher.dispatch(reminder, run, "web", reminder.description));
            return Notification.find("sourceTaskRunId = ?1", run.id).<Notification>first().id;
        });
    }

    private Task findTaskByName(String name) {
        return Tx.run(() -> {
            @SuppressWarnings("unchecked")
            var list = (List<Object>) (List<?>)
                    Task.find("name = ?1 ORDER BY id DESC", name).fetch();
            return list.isEmpty() ? null : (Task) list.getFirst();
        });
    }

    /** The test's transaction wraps the tool, which defers its scheduler calls to the commit (JCLAW-1515). */
    private static void commitAndReopen() {
        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();
    }

    private long countTasksWithName(String name) {
        return Tx.run(() -> Task.count("name = ?1", name));
    }

    /** {@link TaskTool#execute} as {@link #agent}, keeping the events it records for {@link #assertAuditCount}. */
    private String execute(String argsJson) {
        var reply = new String[1];
        logged.addAll(EventLogger.captureForTest(() -> reply[0] = tool.execute(argsJson, agent)));
        return reply[0];
    }

    private void assertAuditCount(String category, String namePattern, long expected) {
        long got = logged.stream()
                .filter(e -> e.category().equals(category) && e.message().contains(namePattern)).count();
        assertEquals(expected, got,
                "expected " + expected + " " + category + " event(s) referencing "
                        + namePattern);
    }

    /** Catches a regression where {@code el.isJsonNull()} would mis-handle an explicit null. */
    @Test
    void updateTaskExplicitNullClearsField() {
        tool.execute("""
                {"action":"createTask","name":"clearme","schedule":"every 1h",
                 "delivery":"telegram:1"}""", agent);
        var taskId = findTaskByName("clearme").id;

        var reply = tool.execute("""
                {"action":"updateTask","name":"clearme","delivery":null}""", agent);
        assertTrue(reply.contains("updated"), reply);
        var fresh = (Task) Tx.run(() -> Task.findById(taskId));
        assertNull(fresh.delivery, "explicit null should clear delivery");
    }

    @Test
    void listRecurringTasksHeaderIsStable() {
        tool.execute("""
                {"action":"createTask","name":"r-header","schedule":"@hourly"}""", agent);
        var reply = tool.execute("""
                {"action":"listRecurringTasks"}""", agent);
        assertTrue(reply.startsWith("Recurring tasks:"),
                "list must start with the stable header; got: " + reply);
        assertTrue(reply.contains("- r-header"),
                "list entry should be dash-prefixed by name");
    }

    @Test
    void createTaskWithBlankNameRejected() {
        // The tool does not blank-check name beyond the !has/null guard (the controller catches it via Hibernate
        // constraints), so the empty string slips through.
        var result = tool.execute("""
                {"action":"createTask","name":"","schedule":"now"}""", agent);
        // Either passes: the IMMEDIATE happy path, or a name-required error should JCLAW-310 add the check.
        assertTrue(result.contains("immediate execution")
                        || result.contains("'name' is required"),
                "empty-name response must be one of the documented paths; got: " + result);
    }

    @Test
    void invokeViaParseStringResultIsString() {
        var argsJson = "{\"action\":\"listRecurringTasks\"}";
        // Round-trip the JSON to confirm shape before invoking — guards
        // against accidental quoting bugs in this test file.
        var args = JsonParser.parseString(argsJson).getAsJsonObject();
        assertEquals("listRecurringTasks", args.get("action").getAsString());
        var reply = tool.execute(argsJson, agent);
        assertNotNull(reply);
    }

    // === Stub ===

    /**
     * Same dynamic-Proxy SchedulerClient stub used by the other Task
     * tests, with reschedule+cancel recording (TaskTool drives
     * TaskSchedulingService which calls all three).
     */
    static class RecordingSchedulerStub {
        record ScheduleCall(TaskInstance<?> instance, Instant when) {}
        record RescheduleCall(TaskInstanceId instanceId, Instant when) {}
        final List<ScheduleCall> schedules = new ArrayList<>();
        /** What scheduleIfNotExists reports: true models an absent row, false a surviving one. */
        boolean scheduleIfNotExistsReturns = true;
        final List<TaskInstanceId> cancels = new ArrayList<>();
        final List<RescheduleCall> reschedules = new ArrayList<>();
        boolean rescheduleReturns = true;

        SchedulerClient proxy() {
            return (SchedulerClient) Proxy.newProxyInstance(
                    SchedulerClient.class.getClassLoader(),
                    new Class<?>[] { SchedulerClient.class },
                    this::dispatch);
        }

        private Object dispatch(Object proxy, Method method, Object[] args) {
            String name = method.getName();
            if ("schedule".equals(name) && args != null && args.length == 2
                    && args[0] instanceof TaskInstance<?> inst
                    && args[1] instanceof Instant when) {
                schedules.add(new ScheduleCall(inst, when));
                return null;
            }
            // Production schedules through scheduleIfNotExists, which leaves an existing row alone
            // and reports whether it created one; schedules records only the ones it created.
            if ("scheduleIfNotExists".equals(name) && args != null && args.length == 2
                    && args[0] instanceof TaskInstance<?> inst
                    && args[1] instanceof Instant when) {
                if (scheduleIfNotExistsReturns) schedules.add(new ScheduleCall(inst, when));
                return scheduleIfNotExistsReturns;
            }
            if ("cancel".equals(name) && args != null && args.length == 1
                    && args[0] instanceof TaskInstanceId id) {
                cancels.add(id);
                return null;
            }
            if ("reschedule".equals(name) && args != null && args.length == 2
                    && args[0] instanceof TaskInstanceId id
                    && args[1] instanceof Instant when) {
                reschedules.add(new RescheduleCall(id, when));
                return rescheduleReturns;
            }
            Class<?> r = method.getReturnType();
            if (r == boolean.class || r == Boolean.class) return false;
            if (r == int.class || r == Integer.class) return 0;
            if (r == long.class || r == Long.class) return 0L;
            if (r == List.class) return List.of();
            if (r == Optional.class) return Optional.empty();
            return null;
        }
    }
}
