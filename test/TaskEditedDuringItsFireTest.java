import com.github.kagkarlsson.scheduler.ScheduledExecution;
import com.github.kagkarlsson.scheduler.SchedulerClient;
import com.github.kagkarlsson.scheduler.exceptions.TaskInstanceCurrentlyExecutingException;
import com.github.kagkarlsson.scheduler.exceptions.TaskInstanceNotFoundException;
import com.github.kagkarlsson.scheduler.task.CompletionHandler;
import com.github.kagkarlsson.scheduler.task.Execution;
import com.github.kagkarlsson.scheduler.task.ExecutionComplete;
import com.github.kagkarlsson.scheduler.task.ExecutionContext;
import com.github.kagkarlsson.scheduler.task.ExecutionOperations;
import com.github.kagkarlsson.scheduler.task.SchedulableInstance;
import com.github.kagkarlsson.scheduler.task.TaskInstance;
import com.github.kagkarlsson.scheduler.task.TaskInstanceId;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import jakarta.persistence.OptimisticLockException;
import jobs.BootConsistencyCheck;
import llm.LlmResilience;
import llm.ProviderRegistry;
import models.Agent;
import models.MessageRole;
import models.Task;
import models.TaskRun;
import models.TaskRunMessage;
import org.hibernate.Session;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import play.db.jpa.JPA;
import play.test.Fixtures;
import play.test.FunctionalTest;
import services.AgentService;
import services.ConfigService;
import services.EventLogger;
import services.JClawFailureHandler;
import services.LostTaskDetector;
import services.NotificationBus;
import services.RestartCutOff;
import services.TaskDeadExecutionHandler;
import services.TaskExecutionHandler;
import services.TaskExecutor;
import services.TaskLifecycleEvents;
import services.TaskRunRegistry;
import services.TaskSchedulingService;
import services.TaskSchedulingServiceTestHooks;
import services.TaskWriteService;
import services.TimezoneResolver;
import services.Tx;
import tools.TaskTool;
import utils.AppClock;
import utils.CircuitBreakers;

import java.io.IOException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * JF-50: an edit of a task's schedule that lands while a fire of it runs is what the task follows once that fire ends,
 * whichever door the edit came through and however the fire ends. The edit itself can change neither the status, which
 * is RUNNING, nor the scheduler row, which the fire holds. A task canceled meanwhile stays canceled, and a fire that a
 * stop of JClaw cut off is left for the next start to close. A reminder that deletes itself once it is sent is kept when
 * it was given a new schedule meanwhile.
 *
 * <p>JF-1803: a one-shot whose run is canceled ends canceled, so that the orphan sweep does not arm it again, unless it
 * was given a new schedule or a run-now waits for that run to end.
 *
 * <p>JF-1805: a task canceled and brought back while its run still works is closed by that run, not run again after it.
 *
 * <p>JF-1813: the same holds for an edit, an unpause or a cancel that lands in the moments in which the fire ends.
 *
 * <p>{@link EventLogger#markShuttingDown} sets a process-global latch, which {@link EventLogger#clear} puts back.
 */
class TaskEditedDuringItsFireTest extends FunctionalTest {

    private static final String MODEL = "jf50-model";
    private static final String NAME = "jf50-task";
    private static final String NINE_DAILY = "0 0 9 * * *";
    private static final String THREE_DAILY = "0 0 15 * * *";
    private static final String LATER = "2099-06-01T09:00";
    private static final String NO_CHOICES = "The AI provider answered with no choices";
    private static final long WAIT_SECONDS = 30;

    /** The two ways a task's schedule is edited. */
    private enum Door { API, TOOL }

    /** The ways a canceled task is brought back. */
    private enum Revival { RUN, REENABLE, RUN_BY_TOOL }

    /** How far a delete by hand has come. */
    private enum Midway { THE_TRANSCRIPT_IS_GONE, THE_RUNS_ARE_GONE }

    /** How the model answers a fire: with text, with a 400, or with a 200 that holds no choices, which is retryable. */
    private enum Model { ANSWERS, REFUSES, SAYS_NOTHING }

    private volatile CountDownLatch asked = new CountDownLatch(1);
    private volatile CountDownLatch released = new CountDownLatch(1);
    private final SchedulerRow row = new SchedulerRow();
    private volatile Model model = Model.ANSWERS;
    private HttpServer llmServer;
    private String provider;
    private Agent agent;

    @BeforeEach
    void setUp() throws IOException {
        Fixtures.deleteDatabase();
        ConfigService.clearCache();
        AuthFixture.seedAdminPassword("changeme");
        assertIsOk(POST("/api/auth/login", "application/json", """
                {"username": "admin", "password": "changeme"}
                """));
        llmServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        llmServer.createContext("/chat/completions", this::answerOnceReleased);
        llmServer.start();
        var suffix = UUID.randomUUID().toString().substring(0, 8);
        provider = "jf50-" + suffix;
        ConfigService.set("provider." + provider + ".baseUrl", "http://127.0.0.1:" + llmServer.getAddress().getPort());
        ConfigService.set("provider." + provider + ".apiKey", "sk-test");
        ConfigService.set("provider." + provider + ".models", "[{\"id\":\"" + MODEL + "\",\"name\":\"JF-50\","
                + "\"contextWindow\":100000,\"maxTokens\":4096}]");
        ProviderRegistry.refresh();
        agent = Tx.run(() -> AgentService.create("jf50-" + suffix, provider, MODEL));
        TaskSchedulingServiceTestHooks.setSchedulerClient(row.client());
        TaskExecutionHandler.setSchedulerClient(row.client());
    }

    @AfterEach
    void tearDown() {
        released.countDown();
        EventLogger.clear();
        TaskSchedulingServiceTestHooks.reset();
        TaskExecutionHandler.setSchedulerClient(null);
        llmServer.stop(0);
        for (var key : new String[] {".baseUrl", ".apiKey", ".models"}) ConfigService.delete("provider." + provider + key);
        CircuitBreakers.remove(LlmResilience.breakerName(provider));
        ProviderRegistry.refresh();
    }

    @ParameterizedTest
    @EnumSource(Door.class)
    void aRunningOneShotMadeRecurringFiresNextOnItsNewScheduleAndIsActive(Door door) throws Exception {
        var task = taskOn("now");

        editDuringItsFire(task, door, NINE_DAILY);

        assertEquals(List.of(Task.Type.CRON, Task.Status.ACTIVE), typeAndStatus(task));
        assertNextFire(TaskSchedulingService.nextOccurrence(stored(task)));
        assertEquals(List.of(TaskRun.Status.COMPLETED), runStatuses(task));
    }

    @ParameterizedTest
    @EnumSource(Door.class)
    void aRunningRecurringTaskMadeOneShotFiresNextAtItsNewTimeAndIsPending(Door door) throws Exception {
        var task = taskOn(NINE_DAILY);

        editDuringItsFire(task, door, LATER);

        assertEquals(List.of(Task.Type.SCHEDULED, Task.Status.PENDING), typeAndStatus(task));
        assertEquals(stored(task).scheduledAt, row.fireAt);
    }

    @Test
    void aRunningOneShotMovedToALaterTimeRunsAgainThen() throws Exception {
        var task = taskOn("now");

        editDuringItsFire(task, Door.TOOL, LATER);

        assertEquals(List.of(Task.Type.SCHEDULED, Task.Status.PENDING), typeAndStatus(task));
        assertEquals(stored(task).scheduledAt, row.fireAt);
    }

    @Test
    void aRunningIntervalTaskGivenANewIntervalWaitsThatLongRatherThanFiringAtOnce() throws Exception {
        var task = taskOn("every 1h");
        var before = AppClock.now();

        editDuringItsFire(task, Door.TOOL, "every 2h");

        assertEquals(List.of(Task.Type.INTERVAL, Task.Status.ACTIVE), typeAndStatus(task));
        var twoHours = Duration.ofHours(2);
        assertFalse(row.fireAt.isBefore(before.plus(twoHours)), "fires at " + row.fireAt);
        assertFalse(row.fireAt.isAfter(AppClock.now().plus(twoHours)), "fires at " + row.fireAt);
    }

    @Test
    void aRunningCronTaskMovedToAnotherHourFiresNextAtThatHour() throws Exception {
        var task = taskOn(NINE_DAILY);

        editDuringItsFire(task, Door.TOOL, "0 0 15 * * *");

        assertEquals(List.of(Task.Type.CRON, Task.Status.ACTIVE), typeAndStatus(task));
        assertEquals("0 0 15 * * *", stored(task).cronExpression);
        assertNextFire(TaskSchedulingService.nextOccurrence(stored(task)));
    }

    @Test
    void aRunningCronTaskGivenOnlyANewTimeZoneFiresNextAtItsHourInThatZone() throws Exception {
        var task = taskOn(NINE_DAILY, "Asia/Tokyo");

        fireAndMeanwhile(task, () -> assertIsOk(PatchFixture.patch(newRequest(), "/api/tasks/" + task, """
                {"timezone": "America/New_York"}""")));

        assertEquals(List.of(Task.Type.CRON, Task.Status.ACTIVE), typeAndStatus(task));
        assertEquals("America/New_York", stored(task).timezone);
        assertNextFire(TaskSchedulingService.nextOccurrence(stored(task)));
    }

    @Test
    void aRunningDatedTaskMovedToAnotherDateRunsAgainThen() throws Exception {
        var task = taskOn(LATER);

        editDuringItsFire(task, Door.TOOL, "2099-07-01T09:00");

        assertEquals(List.of(Task.Type.SCHEDULED, Task.Status.PENDING), typeAndStatus(task));
        assertEquals(LocalDateTime.parse("2099-07-01T09:00").atZone(TimezoneResolver.resolve(stored(task))).toInstant(),
                row.fireAt);
    }

    @ParameterizedTest
    @CsvSource({"now, " + NINE_DAILY + ", COMPLETED, ACTIVE", "now, " + LATER + ", COMPLETED, PENDING",
            NINE_DAILY + ", " + LATER + ", PENDING, PENDING"})
    void anEditThatLandsAfterTheRunEndedButBeforeItsRowIsGoneIsTakenUp(String from, String to, Task.Status atTheEdit,
                                                                      Task.Status atTheEnd) throws Exception {
        var task = taskOn(from);

        fire(task, () -> {}, () -> {
            edit(task, Door.API, to);
            assertEquals(atTheEdit, stored(task).status);
        });

        var edited = stored(task);
        assertEquals(atTheEnd, edited.status);
        if (edited.type.recurring()) assertNextFire(TaskSchedulingService.nextOccurrence(edited));
        else assertEquals(edited.scheduledAt, row.fireAt);
    }

    @Test
    void anEditThatLandsAsItsRowIsRemovedIsTakenUp() throws Exception {
        var task = taskOn("now");
        row.asItGoes = () -> edit(task, Door.API, NINE_DAILY);

        fire(task, () -> {}, () -> {});

        assertEquals(List.of(Task.Type.CRON, Task.Status.ACTIVE), typeAndStatus(task));
        assertNextFire(TaskSchedulingService.nextOccurrence(stored(task)));
    }

    @Test
    void anEditThatLeavesTheScheduleAloneLeavesARunningOneShotToEnd() throws Exception {
        var task = taskOn("now");

        fireAndMeanwhile(task, () -> assertEquals("Task '" + NAME + "' updated.", new TaskTool().execute("""
                {"action":"updateTask","name":"%s","description":"Say more."}""".formatted(NAME), agent)));

        assertEquals(List.of(Task.Type.IMMEDIATE, Task.Status.COMPLETED), typeAndStatus(task));
        assertNull(row.fireAt);
    }

    @Test
    void aOneShotWhoseRunIsCanceledStaysCanceledAndIsNotArmedAgain() throws Exception {
        var task = taskOn("now");

        fireAndMeanwhile(task, () -> cancelRun(task));

        assertEquals(List.of(TaskRun.Status.CANCELLED), runStatuses(task));
        assertEquals(List.of(Task.Type.IMMEDIATE, Task.Status.CANCELLED), typeAndStatus(task));
        assertEquals(0, BootConsistencyCheck.reArmOrphans(row.client()));
        assertNull(row.fireAt);
    }

    @Test
    void aRecurringTaskWhoseRunIsCanceledWaitsForItsNextOccurrence() throws Exception {
        var task = taskOn(NINE_DAILY);

        fireAndMeanwhile(task, () -> cancelRun(task));

        assertEquals(List.of(TaskRun.Status.CANCELLED), runStatuses(task));
        assertEquals(List.of(Task.Type.CRON, Task.Status.ACTIVE), typeAndStatus(task));
        assertNextFire(TaskSchedulingService.nextOccurrence(stored(task)));
    }

    @ParameterizedTest
    @CsvSource({"now, " + LATER + ", PENDING", "now, " + NINE_DAILY + ", ACTIVE", NINE_DAILY + ", " + LATER + ", PENDING"})
    void aTaskGivenANewScheduleBeforeItsRunIsCanceledIsArmedOnThatSchedule(String from, String to, Task.Status atTheEnd)
            throws Exception {
        var task = taskOn(from);

        fireAndMeanwhile(task, () -> {
            edit(task, Door.API, to);
            cancelRun(task);
        });

        assertEquals(List.of(TaskRun.Status.CANCELLED), runStatuses(task));
        var edited = stored(task);
        assertEquals(atTheEnd, edited.status);
        if (edited.type.recurring()) assertNextFire(TaskSchedulingService.nextOccurrence(edited));
        else assertEquals(edited.scheduledAt, row.fireAt);
    }

    @Test
    void aRunNowAskedForWhileACanceledRunIsStillEndingRunsTheOneShotOnce() throws Exception {
        var task = taskOn("now");

        cancelTheRunThenAskForAnother(task);
        assertEquals(Task.Status.PENDING, stored(task).status);
        fireAndMeanwhile(task, () -> {});

        assertEquals(List.of(TaskRun.Status.CANCELLED, TaskRun.Status.COMPLETED), runStatuses(task));
        assertEquals(List.of(Task.Type.IMMEDIATE, Task.Status.COMPLETED), typeAndStatus(task));
        assertNull(row.fireAt);
    }

    @Test
    void aRunNowThatTheRunInFlightAnsweredDoesNotBringTheOneShotBackOnceThatRunIsCanceled() throws Exception {
        var task = taskOn("now");

        fireAndMeanwhile(task, () -> {
            assertIsOk(POST("/api/tasks/" + task + "/run", "application/json", ""));
            cancelRun(task);
        });

        assertEquals(List.of(TaskRun.Status.CANCELLED), runStatuses(task));
        assertEquals(List.of(Task.Type.IMMEDIATE, Task.Status.CANCELLED), typeAndStatus(task));
        assertEquals(0, BootConsistencyCheck.reArmOrphans(row.client()));
    }

    @Test
    void aRunNowReadWhileTheCanceledRunEndsAndCommittedOnceItHasEndedRunsTheTask() throws Exception {
        TaskSchedulingServiceTestHooks.setRunNowRetryDelay(Duration.ofMillis(5));
        var task = taskOn("now");
        var execution = picked(task);
        var body = startAndAwaitTheModelCall(execution);
        cancelRun(task);

        Tx.run(() -> {
            assertEquals(Task.Status.RUNNING, ((Task) Task.findById(task)).status, "as the request reads it");
            TaskSchedulingService.runNow(task);
            endApart(execution, body);
        });
        AwaitFixture.await().untilAsserted(() -> assertNotNull(row.fireAt, "the run-now never armed the task"));
        var again = picked(task);
        end(again, start(again, () -> {}).get(WAIT_SECONDS, TimeUnit.SECONDS));

        assertEquals(List.of(TaskRun.Status.CANCELLED, TaskRun.Status.COMPLETED), runStatuses(task));
        assertEquals(Task.Status.COMPLETED, stored(task).status);
    }

    @Test
    void aRunNowThatMeetsTheEndOfTheCanceledRunBeingSavedWaitsForItAndRunsTheTask() throws Exception {
        var task = taskOn("now");
        Tx.run(() -> {
            Task running = Task.findById(task);
            running.status = Task.Status.RUNNING;
            running.save();
        });

        var pressed = Tx.run(() -> {
            Task ending = Task.findById(task);
            ending.status = TaskSchedulingServiceTestHooks.statusAfterCanceledRun(ending, ending);
            assertEquals(Task.Status.CANCELLED, ending.status);
            ending.save();
            JPA.em().flush();
            var runNow = RaceFixture.fork(() -> {
                TaskSchedulingService.runNow(task);
                return true;
            });
            RaceFixture.awaitASessionWaitingOnThisTransaction();
            assertEquals(Task.Status.PENDING, TaskSchedulingServiceTestHooks.statusAfterCanceledRun(ending, ending),
                    "a run that ends from here on sees the run-now");
            return runNow;
        });
        pressed.get(WAIT_SECONDS, TimeUnit.SECONDS);
        fireAndMeanwhile(task, () -> {});

        assertEquals(List.of(TaskRun.Status.COMPLETED), runStatuses(task));
        assertEquals(Task.Status.COMPLETED, stored(task).status);
    }

    @Test
    void aRunNowAskedForAsTheCanceledRunsFireDropsItsRowKeepsTheRowItArms() throws Exception {
        var task = taskOn("now");
        var request = new AtomicReference<@Nullable CompletableFuture<Boolean>>();

        fire(task, () -> cancelRun(task), () -> row.beforeTheNextCall = () -> {
            request.set(RaceFixture.fork(() -> {
                bringBack(task, Revival.RUN);
                return true;
            }));
            RaceFixture.awaitASessionWaitingOnThisTransaction();
        });
        request.get().get(WAIT_SECONDS, TimeUnit.SECONDS);
        assertNotNull(row.fireAt);
        fireAndMeanwhile(task, () -> {});

        assertEquals(List.of(TaskRun.Status.CANCELLED, TaskRun.Status.COMPLETED), runStatuses(task));
    }

    @Test
    void aRunNowThatBroughtTheTaskBackAfterItsFireSawItCanceledKeepsItsRow() {
        var task = taskOn(LATER);
        cancel();
        var seen = stored(task);
        bringBack(task, Revival.RUN);
        var armed = row.fireAt;
        assertTrue(armed.isBefore(seen.scheduledAt), "armed at " + armed);

        TaskSchedulingServiceTestHooks.armAfterMidFireEdit(seen);

        assertEquals(armed, row.fireAt);
    }

    @ParameterizedTest
    @ValueSource(strings = {"now", NINE_DAILY})
    void aTaskCanceledBetweenARunNowAndItsCommitStaysCanceledAndDoesNotRun(String schedule) throws Exception {
        var task = taskOn(schedule);

        runNowAndCancelBeforeItsCommit(task);

        assertTheRunNowIsSkipped(task, List.of());
    }

    @Test
    void aTaskStoppedOnceAndBroughtBackStaysCanceledWhenItIsCanceledBetweenARunNowAndItsCommit() throws Exception {
        var task = taskOn("now");
        fireAndMeanwhile(task, () -> cancelRun(task));
        bringBack(task, Revival.REENABLE);

        runNowAndCancelBeforeItsCommit(task);

        assertTheRunNowIsSkipped(task, List.of(TaskRun.Status.CANCELLED));
    }

    @Test
    void aTaskCanceledBetweenARunNowAndItsCommitStaysCanceledWhenItsStoppedRunEndsBeforeTheRunNowArmsIt() throws Exception {
        TaskSchedulingServiceTestHooks.setRunNowRetryDelay(Duration.ofMillis(5));
        var task = taskOn("now");
        row.runNowMayArm = new CountDownLatch(1);

        fireAndMeanwhile(task, () -> {
            cancelRun(task);
            runNowAndCancelBeforeItsCommit(task);
        });
        assertCanceledWithNoRow(task);
        row.runNowMayArm.countDown();

        assertTheRunNowIsSkipped(task, List.of(TaskRun.Status.CANCELLED));
    }

    @Test
    void aTaskCanceledBetweenARunNowAndItsCommitKeepsNoRowWhenTheRunNowArmsItAsItsStoppedRunEnds() throws Exception {
        TaskSchedulingServiceTestHooks.setRunNowRetryDelay(Duration.ofMillis(5));
        var task = taskOn("now");
        row.onceItIsGone = () -> AwaitFixture.await().untilAsserted(() -> assertNotNull(row.fireAt));

        fireAndMeanwhile(task, () -> {
            cancelRun(task);
            runNowAndCancelBeforeItsCommit(task);
        });

        assertEquals(List.of(TaskRun.Status.CANCELLED), runStatuses(task));
        assertCanceledWithNoRow(task);
    }

    @Test
    void aTaskCanceledJustBeforeTheAgentsRunNowIsScheduledStaysCanceled() throws Exception {
        var task = taskOn("now");
        cancel();

        TaskSchedulingService.runNow(task);

        assertTheRunNowIsSkipped(task, List.of());
    }

    @ParameterizedTest
    @ValueSource(strings = {"now", NINE_DAILY})
    void aTaskCanceledDuringItsRunBetweenARunNowAndItsCommitStaysCanceled(String schedule) throws Exception {
        var task = taskOn(schedule);

        fireAndMeanwhile(task, () -> runNowAndCancelBeforeItsCommit(task));

        assertEquals(List.of(TaskRun.Status.COMPLETED), runStatuses(task));
        assertCanceledWithNoRow(task);
    }

    @Test
    void aTaskCanceledAfterThatRunNowStaysCanceledAndDoesNotRun() throws Exception {
        TaskSchedulingServiceTestHooks.setRunNowRetryDelay(Duration.ofMillis(5));
        var task = taskOn("now");
        row.runNowMayArm = new CountDownLatch(1);

        fireAndMeanwhile(task, () -> {
            cancelTheRunAndAskForAnother(task);
            cancel();
        });
        assertCanceledWithNoRow(task);
        row.runNowMayArm.countDown();

        assertTheRunNowIsSkipped(task, List.of(TaskRun.Status.CANCELLED));
    }

    @Test
    void aLaterRunThatIsCanceledStaysCanceledThoughARunNowOnceWaitedForThisTask() throws Exception {
        var task = taskOn("now");
        cancelTheRunThenAskForAnother(task);
        asked = new CountDownLatch(1);
        released = new CountDownLatch(1);

        fireAndMeanwhile(task, () -> cancelRun(task));

        assertEquals(List.of(TaskRun.Status.CANCELLED, TaskRun.Status.CANCELLED), runStatuses(task));
        assertEquals(List.of(Task.Type.IMMEDIATE, Task.Status.CANCELLED), typeAndStatus(task));
        assertEquals(0, BootConsistencyCheck.reArmOrphans(row.client()));
    }

    @ParameterizedTest
    @EnumSource(Revival.class)
    void aOneShotCanceledAndBroughtBackDuringItsRunRunsOnlyThatOnce(Revival how) throws Exception {
        var task = taskOn("now");

        fireAndMeanwhile(task, () -> {
            cancel();
            bringBack(task, how);
        });

        assertEquals(List.of(TaskRun.Status.COMPLETED), runStatuses(task));
        assertEquals(List.of(Task.Type.IMMEDIATE, Task.Status.COMPLETED), typeAndStatus(task));
        assertEquals(0, BootConsistencyCheck.reArmOrphans(row.client()));
        assertNull(row.fireAt);
    }

    @ParameterizedTest
    @EnumSource(Revival.class)
    void aOneShotBroughtBackDuringItsRunEndsCanceledOnceThatRunIsCanceled(Revival how) throws Exception {
        var task = taskOn("now");

        fireAndMeanwhile(task, () -> {
            cancel();
            bringBack(task, how);
            cancelRun(task);
        });

        assertEquals(List.of(TaskRun.Status.CANCELLED), runStatuses(task));
        assertEquals(List.of(Task.Type.IMMEDIATE, Task.Status.CANCELLED), typeAndStatus(task));
        assertEquals(0, BootConsistencyCheck.reArmOrphans(row.client()));
    }

    @ParameterizedTest
    @EnumSource(Revival.class)
    void aRecurringTaskBroughtBackDuringItsRunWaitsForItsNextOccurrence(Revival how) throws Exception {
        var task = taskOn(NINE_DAILY);

        fireAndMeanwhile(task, () -> {
            cancel();
            bringBack(task, how);
        });

        assertEquals(List.of(TaskRun.Status.COMPLETED), runStatuses(task));
        assertEquals(List.of(Task.Type.CRON, Task.Status.ACTIVE), typeAndStatus(task));
        assertNextFire(TaskSchedulingService.nextOccurrence(stored(task)));
    }

    /** Nothing would close the task again: its run has ended, and only the delivery keeps the fire going. */
    @Test
    void aTaskBroughtBackWhileItsEndedRunIsStillDeliveringWaitsRatherThanStaysRunning() throws Exception {
        var task = taskOn("now");
        fireAndMeanwhile(task, this::cancel);
        assertEquals(List.of(TaskRun.Status.COMPLETED), runStatuses(task));
        assertTrue(TaskRunRegistry.tryClaimTask(task), "as a fire that is still delivering holds it");
        try {
            bringBack(task, Revival.REENABLE);
        } finally {
            TaskRunRegistry.releaseTask(task);
        }

        assertEquals(Task.Status.PENDING, stored(task).status);
    }

    @Test
    void aTaskCanceledAfterTheEditStaysCanceledWhenItsFireEnds() throws Exception {
        var task = taskOn("now");

        fireAndMeanwhile(task, () -> {
            edit(task, Door.TOOL, NINE_DAILY);
            cancel();
        });

        assertEquals(List.of(Task.Type.CRON, Task.Status.CANCELLED), typeAndStatus(task));
        assertNull(row.fireAt);
    }

    @ParameterizedTest
    @CsvSource({"now, " + LATER, NINE_DAILY + ", " + LATER, "now, " + NINE_DAILY})
    void aTaskCanceledAfterTheEditStaysCanceledWhenItsRunFails(String from, String to) throws Exception {
        model = Model.REFUSES;
        var task = taskOn(from);

        fireAndMeanwhile(task, () -> {
            edit(task, Door.TOOL, to);
            cancel();
        });

        assertEquals(List.of(TaskRun.Status.FAILED), runStatuses(task));
        assertEquals(Task.Status.CANCELLED, stored(task).status);
        assertNull(row.fireAt);
    }

    @ParameterizedTest
    @ValueSource(strings = {"now", NINE_DAILY})
    void aCanceledTaskWhoseScheduleWasNotEditedStaysCanceledWhenItsRunFails(String schedule) throws Exception {
        model = Model.REFUSES;
        var task = taskOn(schedule);

        fireAndMeanwhile(task, this::cancel);

        assertEquals(List.of(TaskRun.Status.FAILED), runStatuses(task));
        assertEquals(Task.Status.CANCELLED, stored(task).status);
        assertNull(row.fireAt);
    }

    @Test
    void aTaskThatLooksLostWhileItsFireGoesOnTakesUpItsNewScheduleWhenTheFireEnds() throws Exception {
        var task = taskOn("now");

        fireAndMeanwhile(task, () -> {
            LostTaskDetector.markLost(List.of(new LostTaskDetector.StaleRow(task, null)));
            edit(task, Door.API, NINE_DAILY);
            assertEquals(List.of(Task.Type.CRON, Task.Status.LOST), typeAndStatus(task));
        });

        assertEquals(List.of(Task.Type.CRON, Task.Status.ACTIVE), typeAndStatus(task));
        assertNextFire(TaskSchedulingService.nextOccurrence(stored(task)));
    }

    @Test
    void aFireThatFailsAfterItsTaskWasMovedToALaterTimeIsRecordedAndTheTaskRunsThen() throws Exception {
        model = Model.REFUSES;
        var task = taskOn("now");

        editDuringItsFire(task, Door.API, LATER);

        assertEquals(List.of(TaskRun.Status.FAILED), runStatuses(task));
        assertEquals(List.of(Task.Type.SCHEDULED, Task.Status.PENDING), typeAndStatus(task));
        assertEquals(stored(task).scheduledAt, row.fireAt);
        assertEquals(0, stored(task).retryCount);
    }

    @Test
    void aFireThatFailsAfterItsTaskWasMadeRecurringMovesOnToTheNewSchedule() throws Exception {
        model = Model.REFUSES;
        var task = taskOn("now");

        editDuringItsFire(task, Door.API, NINE_DAILY);

        assertEquals(List.of(TaskRun.Status.FAILED), runStatuses(task));
        assertEquals(List.of(Task.Type.CRON, Task.Status.ACTIVE), typeAndStatus(task));
        assertNextFire(TaskSchedulingService.nextOccurrence(stored(task)));
    }

    /** A retry would come sooner than the new time and end the task there; the count of retries is the old fire's. */
    @Test
    void aRetryableFailureAfterItsTaskWasMovedToALaterTimeIsNotRetriedBeforeThen() throws Exception {
        model = Model.SAYS_NOTHING;
        var task = taskOn("now");
        Tx.run(() -> {
            Task stored = Task.findById(task);
            stored.retryCount = 2;
            stored.save();
        });

        var logged = loggedForTheAgent(() -> editDuringItsFire(task, Door.TOOL, LATER));

        assertEquals(List.of(TaskRun.Status.FAILED), runStatuses(task));
        assertEquals(List.of(Task.Type.SCHEDULED, Task.Status.PENDING), typeAndStatus(task));
        assertEquals(stored(task).scheduledAt, row.fireAt);
        assertEquals(0, stored(task).retryCount);
        assertEquals(List.of("Task '" + NAME + "' failed (permanent error) after 3 attempt(s): " + NO_CHOICES,
                "Task '" + NAME + "' failed (permanent error): " + NO_CHOICES), logged);
    }

    @Test
    void aRetryableFailureAfterItsTaskWasMadeRecurringKeepsItsRetry() throws Exception {
        model = Model.SAYS_NOTHING;
        var task = taskOn("now");
        var before = AppClock.now();

        var logged = loggedForTheAgent(() -> editDuringItsFire(task, Door.TOOL, NINE_DAILY));

        assertEquals(List.of(TaskRun.Status.FAILED), runStatuses(task));
        assertEquals(List.of(Task.Type.CRON, Task.Status.ACTIVE), typeAndStatus(task));
        assertEquals(1, stored(task).retryCount);
        assertFalse(row.fireAt.isBefore(before.plusSeconds(30)), "fires at " + row.fireAt);
        assertFalse(row.fireAt.isAfter(AppClock.now().plusSeconds(30)), "fires at " + row.fireAt);
        assertEquals(List.of("Task '" + NAME + "' transient failure 1/3, retry in 30s: " + NO_CHOICES), logged);
    }

    // === A change that lands in the moments in which the fire ends (JF-1813) ===

    @ParameterizedTest
    @CsvSource({"now, " + NINE_DAILY + ", ACTIVE", "now, " + LATER + ", PENDING", NINE_DAILY + ", " + LATER + ", PENDING"})
    void aPausedTaskEditedAsItsSkippedRunEndsIsArmedOnItsNewScheduleAndStaysPaused(String from, String to,
                                                                                  Task.Status waiting) throws Exception {
        var task = taskOn(from);
        pause();
        row.asItGoes = () -> edit(task, Door.API, to);

        skip(task);

        assertEquals(waiting, stored(task).status);
        assertTrue(stored(task).paused);
        assertArmedByItsSchedule(task);
    }

    @Test
    void aPausedTaskCanceledAfterAnEditAsItsSkippedRunEndsStaysCanceledWithNoRow() throws Exception {
        var task = taskOn("now");
        pause();
        row.asItGoes = () -> {
            edit(task, Door.API, NINE_DAILY);
            cancel();
        };

        skip(task);

        assertCanceledWithNoRow(task);
    }

    @ParameterizedTest
    @EnumSource(Door.class)
    void aOneShotPausedDuringItsRunAndUnpausedAsThatRunEndsDoesNotRunAgain(Door door) throws Exception {
        var task = taskOn("now");
        var execution = picked(task);
        var body = startAndAwaitTheModelCall(execution);
        pause();
        row.beforeTheNextCall = () -> endApart(execution, body);

        unpause(task, door);

        assertEquals(List.of(TaskRun.Status.COMPLETED), runStatuses(task));
        assertEquals(List.of(Task.Type.IMMEDIATE, Task.Status.COMPLETED), typeAndStatus(task));
        assertNull(row.fireAt);
    }

    @Test
    void anUnpauseReadDuringTheRunAndSavedOnceItEndedLeavesTheOneShotCompleted() throws Exception {
        var task = taskOn("now");
        var execution = picked(task);
        var body = startAndAwaitTheModelCall(execution);
        pause();

        patchReadBefore(task, "{\"paused\": false}", () -> endApart(execution, body));

        assertEquals(List.of(Task.Type.IMMEDIATE, Task.Status.COMPLETED), typeAndStatus(task));
        assertFalse(stored(task).paused);
        assertNull(row.fireAt);
    }

    @ParameterizedTest
    @EnumSource(Door.class)
    void aOneShotWhoseRunWasSkippedWhilePausedIsArmedAgainByAnUnpause(Door door) throws Exception {
        var task = taskOn(LATER);
        pause();
        skip(task);
        assertNull(row.fireAt);

        unpause(task, door);

        assertEquals(List.of(Task.Type.SCHEDULED, Task.Status.PENDING), typeAndStatus(task));
        assertArmedByItsSchedule(task);
    }

    @Test
    void aOneShotCanceledJustAfterItsUnpauseStaysCanceledWithNoRow() throws Exception {
        var task = taskOn(LATER);
        pause();
        skip(task);
        row.beforeTheNextCall = this::cancel;

        unpause(task, Door.TOOL);

        assertCanceledWithNoRow(task);
    }

    @ParameterizedTest
    @CsvSource({"now, " + LATER + ", PENDING", "now, " + NINE_DAILY + ", ACTIVE", NINE_DAILY + ", " + LATER + ", PENDING"})
    void anEditReadDuringTheRunAndSavedOnceItEndedPutsTheTaskOnItsNewSchedule(String from, String to,
                                                                             Task.Status waiting) throws Exception {
        var task = taskOn(from);
        var execution = picked(task);
        var body = startAndAwaitTheModelCall(execution);

        patchReadBefore(task, "{\"schedule\": \"" + to + "\"}", () -> endApart(execution, body));

        assertEquals(waiting, stored(task).status);
        assertArmedByItsSchedule(task);
    }

    @Test
    void anEditReadBeforeACancelAndSavedAfterItLeavesTheTaskCanceledWithNoRow() throws Exception {
        var task = taskOn("now");
        var execution = picked(task);
        var body = startAndAwaitTheModelCall(execution);

        patchReadBefore(task, "{\"schedule\": \"" + LATER + "\"}", () -> {
            apart(this::cancel);
            endApart(execution, body);
        });

        assertCanceledWithNoRow(task);
    }

    /** {@code decided}: the edit lands once the failure is decided, before the row is written. */
    @ParameterizedTest
    @CsvSource({"SAYS_NOTHING, false", "SAYS_NOTHING, true", "REFUSES, false", "REFUSES, true"})
    void aOneShotMovedToALaterTimeAsItsFailureIsHandledRunsThenWithAFullRetryBudget(Model answer, boolean decided)
            throws Exception {
        model = answer;
        var task = taskOn("now");

        failAndMeanwhile(task, decided, () -> edit(task, Door.API, LATER));

        assertEquals(List.of(TaskRun.Status.FAILED), runStatuses(task));
        assertEquals(List.of(Task.Type.SCHEDULED, Task.Status.PENDING), typeAndStatus(task));
        assertArmedByItsSchedule(task);
        assertEquals(0, stored(task).retryCount);
        assertEquals(stored(task).scheduledAt, stored(task).nextRunAt);
    }

    @Test
    void aRecurringTaskGivenANewScheduleOnceItsFailureIsDecidedFiresNextByIt() throws Exception {
        model = Model.REFUSES;
        var task = taskOn(NINE_DAILY);

        failAndMeanwhile(task, true, () -> edit(task, Door.API, THREE_DAILY));

        assertEquals(List.of(Task.Type.CRON, Task.Status.ACTIVE), typeAndStatus(task));
        assertArmedByItsSchedule(task);
    }

    @ParameterizedTest
    @CsvSource({"now, false", "now, true", NINE_DAILY + ", false", NINE_DAILY + ", true"})
    void aTaskCanceledAsARetryableFailureIsHandledStaysCanceledWithNoRow(String schedule, boolean decided) throws Exception {
        model = Model.SAYS_NOTHING;
        var task = taskOn(schedule);

        failAndMeanwhile(task, decided, this::cancel);

        assertCanceledWithNoRow(task);
    }

    @ParameterizedTest
    @CsvSource({"now, SAYS_NOTHING", "now, REFUSES", NINE_DAILY + ", SAYS_NOTHING", NINE_DAILY + ", REFUSES"})
    void aTaskWhoseCancelIsBeingSavedAsItsFailureIsDecidedStaysCanceledWithNoRow(String schedule, Model answer)
            throws Exception {
        model = answer;
        var task = taskOn(schedule);
        var execution = picked(task);
        var body = startAndAwaitTheModelCall(execution);
        released.countDown();
        var failed = body.get(WAIT_SECONDS, TimeUnit.SECONDS);
        assertNotNull(failed.failure());

        RaceFixture.whileSaving(() -> saveCanceled(task), () -> {
            end(execution, failed);
            return true;
        });

        assertEquals(List.of(TaskRun.Status.FAILED), runStatuses(task));
        assertCanceledWithNoRow(task);
    }

    @ParameterizedTest
    @ValueSource(strings = {"now", NINE_DAILY})
    void aTaskWhoseCancelIsBeingSavedAsItsRunCompletesStaysCanceledWithNoRow(String schedule) throws Exception {
        var task = taskOn(schedule);
        var execution = picked(task);
        var body = startAndAwaitTheModelCall(execution);

        var completed = RaceFixture.whileSaving(() -> saveCanceled(task), () -> {
            released.countDown();
            return body.join();
        });
        end(execution, completed);

        assertEquals(List.of(TaskRun.Status.COMPLETED), runStatuses(task));
        assertCanceledWithNoRow(task);
    }

    @ParameterizedTest
    @CsvSource({THREE_DAILY + ", ACTIVE", LATER + ", PENDING"})
    void anEditThatLandsJustBeforeTheNextRunIsSetMovesThatRunToTheNewSchedule(String to, Task.Status waiting)
            throws Exception {
        var task = taskOn(NINE_DAILY);

        fire(task, () -> {}, () -> row.beforeTheNextCall = () -> edit(task, Door.API, to));

        assertEquals(waiting, stored(task).status);
        assertArmedByItsSchedule(task);
    }

    @Test
    void aNewIntervalThatLandsJustBeforeTheNextRunIsSetIsWaitedInFull() throws Exception {
        var task = taskOn("every 1h");
        var before = AppClock.now();

        fire(task, () -> {}, () -> row.beforeTheNextCall = () -> edit(task, Door.API, "every 2h"));

        assertEquals(List.of(Task.Type.INTERVAL, Task.Status.ACTIVE), typeAndStatus(task));
        var twoHours = Duration.ofHours(2);
        assertFalse(row.fireAt.isBefore(before.plus(twoHours)), "fires at " + row.fireAt);
        assertFalse(row.fireAt.isAfter(AppClock.now().plus(twoHours)), "fires at " + row.fireAt);
    }

    @Test
    void aRecurringTaskCanceledJustBeforeItsNextRunIsSetStaysCanceledWithNoRow() throws Exception {
        var task = taskOn(NINE_DAILY);

        fire(task, () -> {}, () -> row.beforeTheNextCall = this::cancel);

        assertCanceledWithNoRow(task);
    }

    @Test
    void aRecurringTaskCanceledDuringItsRunHasNoRowOnceThatRunEnds() throws Exception {
        var task = taskOn(NINE_DAILY);

        fireAndMeanwhile(task, this::cancel);

        assertEquals(List.of(TaskRun.Status.COMPLETED), runStatuses(task));
        assertCanceledWithNoRow(task);
    }

    /** Removed sooner, it would leave the row that a fire ending before the commit then sets. */
    @Test
    void theApiRemovesACanceledTasksRowOnlyOnceTheCancelIsCommitted() {
        var task = taskOn(NINE_DAILY);
        var found = new AtomicReference<Task.@Nullable Status>();
        row.beforeTheNextCall = () -> found.set(Tx.inOwnTransaction(() -> Task.<Task>findById(task).status));

        assertIsOk(POST("/api/tasks/" + task + "/cancel", "application/json", ""));

        assertEquals(Task.Status.CANCELLED, found.get());
        assertCanceledWithNoRow(task);
    }

    /** The edit's own arm ran first: an INTERVAL task fires at once on it, and that fire holds the row. */
    @Test
    void aFireTheEditStartedItselfIsNeitherMovedNorTakenOutOfRunning() throws Exception {
        var task = taskOn(NINE_DAILY);
        var firedAt = AppClock.now();

        fire(task, () -> {}, () -> row.beforeTheNextCall = () -> {
            edit(task, Door.API, "every 2h");
            Tx.run(() -> {
                Task stored = Task.findById(task);
                stored.status = Task.Status.RUNNING;
                stored.save();
            });
            row.fireAt = firedAt;
            row.picked = true;
        });

        assertEquals(List.of(Task.Type.INTERVAL, Task.Status.RUNNING), typeAndStatus(task));
        assertEquals(firedAt, row.fireAt);
    }

    // === JClaw stops while the task runs (JF-355) ===

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aRecurringTaskCutOffAfterTheEditIsClosedByTheNextStartAndFollowsItsNewSchedule(boolean looksLost)
            throws Exception {
        var task = taskOn("now");

        var told = cutOffByAStopThenStartAgain(task, () -> {
            if (looksLost) LostTaskDetector.markLost(List.of(new LostTaskDetector.StaleRow(task, null)));
            edit(task, Door.TOOL, NINE_DAILY);
        });

        assertEquals(List.of("Task '" + NAME + "' failed (cut off by a restart): " + RestartCutOff.RECURRING_ERROR), told);
        assertEquals(List.of(Task.Type.CRON, Task.Status.ACTIVE), typeAndStatus(task));
        assertNextFire(TaskSchedulingService.nextOccurrence(stored(task)));
    }

    @Test
    void aOneShotTaskCutOffAfterTheEditIsClosedByTheNextStartAndDoesNotRunAtItsOldCronTime() throws Exception {
        var task = taskOn(NINE_DAILY);

        var told = cutOffByAStopThenStartAgain(task, () -> edit(task, Door.TOOL, LATER));

        assertEquals(List.of("Task '" + NAME + "' failed (cut off by a restart): " + RestartCutOff.ONE_SHOT_ERROR), told);
        assertEquals(List.of(Task.Type.SCHEDULED, Task.Status.FAILED), typeAndStatus(task));
        assertNull(row.fireAt);
    }

    @Test
    void aRunThatEndedBeforeJClawStoppedStillPutsItsTaskOnTheNewSchedule() throws Exception {
        var task = taskOn("now");

        fire(task, () -> edit(task, Door.TOOL, NINE_DAILY), EventLogger::markShuttingDown);
        EventLogger.clear();

        assertEquals(List.of(TaskRun.Status.COMPLETED), runStatuses(task));
        assertEquals(List.of(Task.Type.CRON, Task.Status.ACTIVE), typeAndStatus(task));
        assertNextFire(TaskSchedulingService.nextOccurrence(stored(task)));
    }

    @Test
    void aCutOffTaskWhoseScheduleWasNotEditedKeepsItsNextOccurrence() throws Exception {
        model = Model.REFUSES;
        var task = taskOn(NINE_DAILY);

        fireAndMeanwhile(task, EventLogger::markShuttingDown);
        EventLogger.clear();

        assertEquals(List.of(Task.Type.CRON, Task.Status.RUNNING), typeAndStatus(task));
        assertNextFire(TaskSchedulingService.nextOccurrence(stored(task)));
    }

    /** What fails here is the fire's own bookkeeping: a failed model call no longer throws once JClaw stops. */
    @Test
    void aFireThatThrowsWhileJClawStopsIsLeftForTheNextStartThoughItsTaskWasMovedToALaterTime() throws Exception {
        var task = taskOn("now");
        var execution = picked(task);
        var failure = new IllegalStateException("the database is closed");

        var ending = start(execution, () -> {
            edit(task, Door.TOOL, LATER);
            EventLogger.markShuttingDown();
            throw failure;
        }).get(WAIT_SECONDS, TimeUnit.SECONDS);
        end(execution, ending);
        EventLogger.clear();

        assertSame(failure, ending.failure());
        assertTrue(row.picked, "the next start ends the row");
        assertEquals(List.of(Task.Type.SCHEDULED, Task.Status.RUNNING), typeAndStatus(task));
        assertEquals(List.of(TaskRun.Status.RUNNING), runStatuses(task));
    }

    @Test
    void aCheckForAnEditThatCannotReadTheTaskIsLoggedAndAnswersNone() throws Exception {
        var check = TaskSchedulingService.class.getDeclaredMethod("editedSince", Task.class);
        check.setAccessible(true);
        var task = taskOn("now");
        var fired = stored(task);
        edit(task, Door.TOOL, NINE_DAILY);
        assertEquals(task, ((Task) check.invoke(null, fired)).id);
        var answered = new AtomicReference<@Nullable Object>("not asked");

        // The check joins this transaction, whose connection is gone, so its read fails as one on a lost database does.
        var logged = EventLogger.captureForTest(() -> assertThrows(RuntimeException.class, () -> Tx.run(() -> {
            JPA.em().unwrap(Session.class).doWork(Connection::close);
            answered.set(check.invoke(null, fired));
            return null;
        })));

        assertNull(answered.get());
        assertEquals(1, logged.stream().filter(e -> e.message().startsWith(
                "Task id " + task + ": could not check for a schedule edit made while it ran: ")).count());
    }

    @Test
    void aReminderThatDeletesItselfIsGoneOnceItIsDelivered() {
        var task = reminderOn("now");

        send(task, Supplier::get);

        assertNull(stored(task));
        assertNull(row.fireAt);
    }

    @ParameterizedTest
    @CsvSource({
            "now, API, " + NINE_DAILY + ", CRON, ACTIVE",
            "now, TOOL, " + NINE_DAILY + ", CRON, ACTIVE",
            "now, TOOL, " + LATER + ", SCHEDULED, PENDING",
            LATER + ", API, 2099-07-01T09:00, SCHEDULED, PENDING"
    })
    void aReminderGivenANewScheduleWhileItIsSentIsKeptAndFiresOnIt(String from, Door door, String to, Task.Type type,
                                                                    Task.Status waiting) {
        var task = reminderOn(from);

        send(task, rest -> {
            edit(task, door, to);
            return rest.get();
        });

        assertKeptOnItsNewSchedule(task, type, waiting);
    }

    @ParameterizedTest
    @CsvSource({NINE_DAILY + ", CRON, ACTIVE", LATER + ", SCHEDULED, PENDING"})
    void aReminderWhoseNewScheduleIsBeingSavedAsItsDeleteIsDecidedIsKeptAndFiresOnIt(String to, Task.Type type,
                                                                                      Task.Status waiting) {
        var task = reminderOn("now");

        send(task, rest -> RaceFixture.whileSaving(() -> patchReadBefore(task, """
                {"schedule": "%s"}""".formatted(to), () -> {}), rest));

        assertKeptOnItsNewSchedule(task, type, waiting);
    }

    @Test
    void anEditSavedOnceItsReminderHasDeletedItselfFailsAndArmsNothing() {
        var task = reminderOn("now");

        send(task, rest -> {
            var ended = new AtomicReference<Ending>();
            var patch = """
                    {"schedule": "%s"}""".formatted(NINE_DAILY);
            Runnable deleted = () -> apart(() -> ended.set(rest.get()));
            assertThrows(OptimisticLockException.class, () -> patchReadBefore(task, patch, deleted));
            return ended.get();
        });

        assertNull(stored(task));
        assertNull(row.fireAt);
    }

    /** As the checkbox on the Reminders page does. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aReminderToldWhileItIsSentWhetherToDeleteItselfDoesAsItWasTold(boolean deletesItself) {
        var task = reminderOn("now", !deletesItself);

        send(task, rest -> {
            assertIsOk(PatchFixture.patch(newRequest(), "/api/tasks/" + task, """
                    {"autoDeleteOnComplete": %b}""".formatted(deletesItself)));
            return rest.get();
        });

        assertEquals(deletesItself ? 0 : 1, Tx.run(() -> Task.count("id = ?1", task)));
        assertNull(row.fireAt);
    }

    @Test
    void aReminderThatStaysDoesNotWaitForItsRunsRow() {
        var task = reminderOn("now", false);

        var failed = loggedOfAFailedDelete(() -> send(task, rest -> RaceFixture.whileHolding(
                () -> JPA.em().createQuery("UPDATE TaskRun SET outputSummary = 'Held' WHERE task.id = :id")
                        .setParameter("id", task).executeUpdate(), rest)));

        assertEquals(List.of(), failed);
        assertEquals(1, Tx.run(() -> Task.count("id = ?1", task)));
    }

    /** It takes the transcript, the runs and then the task: with the fire in another order, each waits for the other. */
    @ParameterizedTest
    @EnumSource(Midway.class)
    void aDeleteByHandThatIsMidwayAsTheReminderIsToDeleteItselfGoesThrough(Midway midway) {
        var task = reminderOn("now");

        var failed = loggedOfAFailedDelete(() -> send(task, rest -> {
            var ending = new AtomicReference<CompletableFuture<Ending>>();
            Runnable theFireGoesOn = () -> {
                ending.set(RaceFixture.fork(rest));
                RaceFixture.awaitASessionWaitingOnThisTransaction();
            };
            if (midway == Midway.THE_TRANSCRIPT_IS_GONE) addATranscript(task);
            Tx.run(() -> {
                Task byHand = Task.findById(task);
                switch (midway) {
                    case THE_TRANSCRIPT_IS_GONE -> {
                        // What the delete below does first, done ahead of it so that the fire meets it at that point.
                        JPA.em().createQuery("DELETE FROM TaskRunMessage").executeUpdate();
                        theFireGoesOn.run();
                    }
                    case THE_RUNS_ARE_GONE -> row.beforeTheNextCall = theFireGoesOn;
                }
                TaskWriteService.deleteWithHistory(byHand);
            });
            return ending.get().orTimeout(WAIT_SECONDS, TimeUnit.SECONDS).join();
        }));

        assertEquals(List.of(), failed);
        assertNull(stored(task));
    }

    // === Helpers ===

    private static List<EventLogger.Captured> loggedOfAFailedDelete(Runnable body) {
        return EventLogger.captureMatchingForTest(
                e -> e.message().startsWith("TaskExecutor.autoDeleteIfRequested: failed "), _ -> body.run());
    }

    private static void addATranscript(Long taskId) {
        Tx.run(() -> {
            var message = new TaskRunMessage();
            message.taskRun = TaskRun.find("task.id = ?1", taskId).first();
            message.turnIndex = 0;
            message.role = MessageRole.ASSISTANT;
            message.content = "Hello.";
            message.save();
        });
    }

    private Long reminderOn(String schedule) {
        return reminderOn(schedule, true);
    }

    private Long reminderOn(String schedule, boolean deletesItself) {
        var task = taskOn(schedule);
        Tx.run(() -> {
            Task stored = Task.findById(task);
            stored.payloadType = "reminder";
            stored.autoDeleteOnComplete = deletesItself;
            stored.delivery = "web";
            stored.save();
        });
        return task;
    }

    /**
     * Fires the reminder and, once it is delivered but before the fire decides whether to delete it, {@code meanwhile}:
     * its argument lets the fire go on and answers how the fire's run ended.
     */
    private void send(Long taskId, Function<Supplier<Ending>, Ending> meanwhile) {
        var delivered = new CountDownLatch(1);
        var mayGoOn = new CountDownLatch(1);
        var unsubscribe = NotificationBus.subscribeEvents((type, data) -> {
            if (!TaskLifecycleEvents.BUS_DELIVERY_SETTLED.equals(type) || !taskId.equals(data.get("taskId"))) return;
            delivered.countDown();
            RaceFixture.awaitLatch(mayGoOn);
        });
        try {
            var execution = picked(taskId);
            var body = start(execution, () -> {});
            RaceFixture.awaitLatch(delivered);
            end(execution, meanwhile.apply(() -> {
                mayGoOn.countDown();
                return body.orTimeout(WAIT_SECONDS, TimeUnit.SECONDS).join();
            }));
        } finally {
            mayGoOn.countDown();
            unsubscribe.run();
        }
    }

    private void assertKeptOnItsNewSchedule(Long taskId, Task.Type type, Task.Status waiting) {
        assertEquals(1, Tx.run(() -> Task.count("id = ?1", taskId)), "the reminder was deleted");
        assertEquals(List.of(type, waiting), typeAndStatus(taskId));
        assertArmedByItsSchedule(taskId);
        var run = Tx.run(() -> TaskRun.find("task.id = ?1", taskId).<TaskRun>first());
        assertEquals(TaskRun.DeliveryStatus.DELIVERED, run.deliveryStatus);
    }

    private void answerOnceReleased(HttpExchange exchange) throws IOException {
        asked.countDown();
        try {
            assertTrue(released.await(WAIT_SECONDS, TimeUnit.SECONDS), "the test never released the model's answer");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
        switch (model) {
            case ANSWERS -> LlmReplyFixture.send(exchange, """
                    {"choices":[{"index":0,"message":{"role":"assistant","content":"Done."},"finish_reason":"stop"}],
                     "usage":{"prompt_tokens":10,"completion_tokens":5}}""");
            case SAYS_NOTHING -> LlmReplyFixture.send(exchange, """
                    {"choices":[],"usage":{"prompt_tokens":10,"completion_tokens":0}}""");
            case REFUSES -> refuse(exchange);
        }
    }

    private static void refuse(HttpExchange exchange) throws IOException {
        var refusal = "{\"error\":{\"message\":\"bad request\"}}".getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(400, refusal.length);
        try (var body = exchange.getResponseBody()) {
            body.write(refusal);
        }
    }

    private Long taskOn(String schedule) {
        return taskOn(schedule, null);
    }

    private Long taskOn(String schedule, @Nullable String zone) {
        new TaskTool().execute("""
                {"action":"createTask","name":"%s","description":"Say hello.","schedule":"%s","delivery":"none"%s}"""
                .formatted(NAME, schedule, zone == null ? "" : ",\"timezone\":\"" + zone + "\""), agent);
        return Tx.run(() -> Task.find("name = ?1", NAME).<Task>first().id);
    }

    private void cancel() {
        assertEquals("Task '" + NAME + "' canceled.", new TaskTool().execute("""
                {"action":"cancelTask","name":"%s"}""".formatted(NAME), agent));
    }

    private static void saveCanceled(Long taskId) {
        Task task = Task.findById(taskId);
        task.status = Task.Status.CANCELLED;
        task.save();
    }

    private void runNowAndCancelBeforeItsCommit(Long taskId) {
        Tx.run(() -> {
            TaskSchedulingService.runNow(taskId);
            RaceFixture.fork(() -> {
                cancel();
                return true;
            }).join();
        });
    }

    /** Takes the fire a run-now armed: the task, which was canceled, is not run by it and keeps the runs it had. */
    private void assertTheRunNowIsSkipped(Long taskId, List<TaskRun.Status> runs) throws Exception {
        AwaitFixture.await().untilAsserted(() -> assertNotNull(row.fireAt));
        assertEquals(Task.Status.CANCELLED, stored(taskId).status);
        var execution = picked(taskId);
        end(execution, start(execution, () -> {}).get(WAIT_SECONDS, TimeUnit.SECONDS));
        assertEquals(runs, runStatuses(taskId));
        assertCanceledWithNoRow(taskId);
    }

    private void pause() {
        assertEquals("Task '" + NAME + "' paused.", new TaskTool().execute("""
                {"action":"pause","name":"%s"}""".formatted(NAME), agent));
    }

    private void unpause(Long taskId, Door door) {
        switch (door) {
            case API -> assertIsOk(PatchFixture.patch(newRequest(), "/api/tasks/" + taskId, "{\"paused\": false}"));
            case TOOL -> assertEquals("Task '" + NAME + "' resumed.", new TaskTool().execute("""
                    {"action":"resume","name":"%s"}""".formatted(NAME), agent));
        }
    }

    /** Patches the task as the API does, {@code meanwhile} landing between the request's read of it and its save. */
    private static void patchReadBefore(Long taskId, String patch, Runnable meanwhile) {
        var body = JsonParser.parseString(patch).getAsJsonObject();
        Tx.run(() -> {
            Task read = Task.findById(taskId);
            var schedule = TaskWriteService.patchedSchedule(read, body);
            meanwhile.run();
            var outcome = TaskWriteService.applyPatch(read, body, schedule, true);
            read.save();
            if (outcome.rearm()) TaskSchedulingService.update(read);
        });
    }

    private void bringBack(Long taskId, Revival how) {
        switch (how) {
            case RUN -> assertIsOk(POST("/api/tasks/" + taskId + "/run", "application/json", ""));
            case REENABLE -> assertIsOk(POST("/api/tasks/" + taskId + "/reenable", "application/json", ""));
            case RUN_BY_TOOL -> assertEquals("Task '" + NAME + "' run-now triggered (revived 1 from CANCELLED).",
                    new TaskTool().execute("""
                            {"action":"runNow","name":"%s"}""".formatted(NAME), agent));
        }
    }

    /** Cancels the task's run as the Stop button does. */
    private void cancelRun(Long taskId) {
        var runId = Tx.run(() -> TaskRun.find("task.id = ?1 AND status = ?2", taskId, TaskRun.Status.RUNNING)
                .<TaskRun>first().id);
        assertIsOk(POST("/api/task-runs/" + runId + "/cancel", "application/json", ""));
    }

    private void cancelTheRunAndAskForAnother(Long taskId) {
        cancelRun(taskId);
        assertIsOk(POST("/api/tasks/" + taskId + "/run", "application/json", ""));
    }

    /** Fires the task, cancels its run and asks for another while the model call still waits. */
    private void cancelTheRunThenAskForAnother(Long taskId) throws Exception {
        TaskSchedulingServiceTestHooks.setRunNowRetryDelay(Duration.ofMillis(5));
        fire(taskId, () -> cancelTheRunAndAskForAnother(taskId), () -> {});
        AwaitFixture.await().untilAsserted(() -> assertNotNull(row.fireAt, "the run-now never armed the task"));
    }

    private void edit(Long taskId, Door door, String schedule) {
        switch (door) {
            case API -> assertIsOk(PatchFixture.patch(newRequest(), "/api/tasks/" + taskId, """
                    {"schedule": "%s"}""".formatted(schedule)));
            case TOOL -> assertEquals("Task '" + NAME + "' updated.", new TaskTool().execute("""
                    {"action":"updateTask","name":"%s","schedule":"%s"}""".formatted(NAME, schedule), agent));
        }
    }

    private void editDuringItsFire(Long taskId, Door door, String schedule) throws Exception {
        fireAndMeanwhile(taskId, () -> {
            edit(taskId, door, schedule);
            assertEquals(Task.Status.RUNNING, stored(taskId).status);
        });
    }

    private void fireAndMeanwhile(Long taskId, Runnable meanwhile) throws Exception {
        fire(taskId, meanwhile, () -> {});
        assertFalse(row.picked, "the fire kept its scheduler row");
    }

    /**
     * Fires the task as db-scheduler does: runs {@code meanwhile} while its model call waits and {@code afterTheRun}
     * once the run has ended, then has the fire's completion or the failure handler end its row.
     */
    private void fire(Long taskId, Runnable meanwhile, Runnable afterTheRun) throws Exception {
        var execution = picked(taskId);
        var body = start(execution, () -> {});
        assertTrue(asked.await(WAIT_SECONDS, TimeUnit.SECONDS), "the fire never called the model");
        meanwhile.run();
        released.countDown();
        var ending = body.get(WAIT_SECONDS, TimeUnit.SECONDS);
        afterTheRun.run();
        end(execution, ending);
    }

    /** Fires the task while it is paused, so that its run is skipped. */
    private void skip(Long taskId) throws Exception {
        var execution = picked(taskId);
        end(execution, start(execution, () -> {}).get(WAIT_SECONDS, TimeUnit.SECONDS));
        assertEquals(List.of(), runStatuses(taskId));
    }

    /** Fires the task, whose run fails, {@code meanwhile} landing before the failure is decided or just after. */
    private void failAndMeanwhile(Long taskId, boolean decided, Runnable meanwhile) throws Exception {
        if (decided) row.asItGoes = meanwhile;
        fire(taskId, () -> {}, decided ? () -> {} : meanwhile);
    }

    private CompletableFuture<Ending> startAndAwaitTheModelCall(Execution execution) throws InterruptedException {
        var body = start(execution, () -> {});
        assertTrue(asked.await(WAIT_SECONDS, TimeUnit.SECONDS), "the fire never called the model");
        return body;
    }

    /** Lets the model answer and the fire end, its scheduler row included, clear of the caller's transaction. */
    private void endApart(Execution execution, CompletableFuture<Ending> body) {
        released.countDown();
        apart(() -> end(execution, body.join()));
    }

    private static void apart(Runnable step) {
        CompletableFuture.runAsync(step, Thread::startVirtualThread).orTimeout(WAIT_SECONDS, TimeUnit.SECONDS).join();
    }

    private Execution picked(Long taskId) {
        row.picked = true;
        return new Execution(AppClock.now(), new TaskInstance<Void>(TaskExecutionHandler.TASK_NAME, taskId.toString()));
    }

    /** Runs the fire's body on a thread of its own, {@code onceItsRunIsOpen} on that thread before the model is asked. */
    private static CompletableFuture<Ending> start(Execution execution, Runnable onceItsRunIsOpen) {
        var ended = new CompletableFuture<Ending>();
        var instance = new TaskInstance<Void>(TaskExecutionHandler.TASK_NAME, execution.taskInstance.getId());
        var context = new ExecutionContext(null, execution, null, null);
        Thread.ofVirtual().start(() -> {
            try {
                ended.complete(new Ending(TaskExecutor.callWithRunCheckHooksForTest(onceItsRunIsOpen, () -> {},
                        () -> TaskExecutionHandler.buildTask().execute(instance, context)), null));
            } catch (RuntimeException e) {
                ended.complete(new Ending(null, e));
            }
        });
        return ended;
    }

    private void end(Execution execution, Ending ending) {
        var now = AppClock.now();
        var operations = row.operations(execution);
        if (ending.completion() != null) {
            ending.completion().complete(ExecutionComplete.success(execution, now, now), operations);
        } else {
            new JClawFailureHandler().onFailure(ExecutionComplete.failure(execution, now, now, ending.failure()), operations);
        }
    }

    /**
     * A stop of JClaw cuts the task's fire off after {@code edit}, and the next start closes it: what that start says of
     * the task. The fire leaves its run and its row as they are, and db-scheduler gives the row up some two minutes on.
     */
    private List<String> cutOffByAStopThenStartAgain(Long taskId, Runnable edit) throws Exception {
        model = Model.REFUSES;
        fire(taskId, () -> {
            edit.run();
            EventLogger.markShuttingDown();
        }, () -> {});
        EventLogger.clear();
        assertEquals(List.of(TaskRun.Status.RUNNING), runStatuses(taskId));
        assertTrue(row.picked, "the next start ends the row");

        var told = loggedForTheAgent(() -> BootConsistencyCheck.reconcileOrphanedRuns(AppClock.now()));

        assertEquals(List.of(TaskRun.Status.FAILED), runStatuses(taskId));
        var execution = picked(taskId);
        var now = AppClock.now();
        new TaskDeadExecutionHandler().deadExecution(ExecutionComplete.failure(execution, now, now, null),
                row.operations(execution));
        assertFalse(row.picked, "the next start kept the scheduler row");
        return told;
    }

    private interface Step {
        void run() throws Exception;
    }

    /** What {@code body} logged of the task's failures, on any thread. */
    private List<String> loggedForTheAgent(Step body) throws Exception {
        var failed = new AtomicReference<@Nullable Exception>();
        var logged = EventLogger.captureMatchingForTest(e -> agent.name.equals(e.agentId()), _ -> {
            try {
                body.run();
            } catch (Exception e) {
                failed.set(e);
            }
        });
        if (failed.get() != null) throw failed.get();
        return logged.stream().map(EventLogger.Captured::message)
                .filter(m -> m.startsWith("Task '" + NAME + "' failed (") || m.startsWith("Task '" + NAME + "' transient"))
                .toList();
    }

    private record Ending(@Nullable CompletionHandler<Void> completion, @Nullable RuntimeException failure) {}

    private static Task stored(Long taskId) {
        return Tx.run(() -> Task.<Task>findById(taskId));
    }

    private static List<Object> typeAndStatus(Long taskId) {
        var task = stored(taskId);
        return List.of(task.type, task.status);
    }

    private static List<TaskRun.Status> runStatuses(Long taskId) {
        return Tx.run(() -> TaskRun.find("task.id = ?1", taskId).<TaskRun>fetch().stream().map(r -> r.status).toList());
    }

    /** {@code expected} is counted from now, so a 09:00 passing between the fire's end and this call is a day later. */
    private void assertNextFire(@Nullable Instant expected) {
        assertNotNull(expected);
        assertNotNull(row.fireAt, "nothing is scheduled");
        assertTrue(Arrays.asList(expected, expected.minus(Duration.ofDays(1))).contains(row.fireAt),
                "fires at " + row.fireAt + ", expected " + expected);
    }

    private void assertArmedByItsSchedule(Long taskId) {
        var task = stored(taskId);
        if (task.type.recurring()) assertNextFire(TaskSchedulingService.nextOccurrence(task));
        else assertEquals(task.scheduledAt, row.fireAt);
    }

    private void assertCanceledWithNoRow(Long taskId) {
        assertEquals(Task.Status.CANCELLED, stored(taskId).status);
        assertNull(row.fireAt);
    }

    /** The one scheduler row a task has, answering as db-scheduler does while a fire holds it. */
    private static final class SchedulerRow {
        private volatile @Nullable Instant fireAt;
        private volatile boolean picked;
        /** Runs while the fire still holds the row it is about to remove or move. */
        private Runnable asItGoes = () -> {};
        /** Runs once the fire has removed its row, before the fire looks at what became of its task. */
        private Runnable onceItIsGone = () -> {};
        /** Holds a run-now that finds the row free, and not one that finds a fire still on it. */
        private volatile CountDownLatch runNowMayArm = new CountDownLatch(0);
        /** Runs once, ahead of the next call; an insert it makes comes after that call's own, whose row is in its way. */
        private volatile @Nullable Runnable beforeTheNextCall;
        private volatile boolean anInsertIsUnderWay;
        /** When that hook's own insert would fire: it goes in the moment the row in its way is canceled. */
        private volatile @Nullable Instant insertInWaiting;

        SchedulerClient client() {
            return (SchedulerClient) Proxy.newProxyInstance(SchedulerClient.class.getClassLoader(),
                    new Class<?>[] {SchedulerClient.class}, this::dispatch);
        }

        private @Nullable Object dispatch(Object proxy, Method method, Object @Nullable [] args) throws InterruptedException {
            var first = beforeTheNextCall;
            if (first != null) {
                beforeTheNextCall = null;
                anInsertIsUnderWay = "scheduleIfNotExists".equals(method.getName());
                first.run();
                anInsertIsUnderWay = false;
            }
            return switch (method.getName()) {
                case "scheduleIfNotExists" -> {
                    if (anInsertIsUnderWay) insertInWaiting = (Instant) args[1];
                    if (fireAt != null || anInsertIsUnderWay) yield false;
                    fireAt = (Instant) args[1];
                    yield true;
                }
                case "getScheduledExecutionsForTask" -> {
                    if (fireAt != null) throw new UnsupportedOperationException("a listing of an armed row");
                    yield List.of();
                }
                case "getScheduledExecution" -> {
                    var id = (TaskInstanceId) args[0];
                    yield Optional.ofNullable(fireAt).map(at -> new ScheduledExecution<>(Object.class,
                            new Execution(at, new TaskInstance<>(id.getTaskName(), id.getId()))));
                }
                case "tryReschedule" -> {
                    if (picked || fireAt == null) yield false;
                    fireAt = (Instant) args[1];
                    yield true;
                }
                case "reschedule" -> {
                    var id = (TaskInstanceId) args[0];
                    if (picked) throw new TaskInstanceCurrentlyExecutingException(id.getTaskName(), id.getId());
                    assertTrue(runNowMayArm.await(WAIT_SECONDS, TimeUnit.SECONDS), "the run-now was never let on");
                    if (fireAt == null) throw new TaskInstanceNotFoundException(id.getTaskName(), id.getId());
                    fireAt = (Instant) args[1];
                    yield true;
                }
                case "cancel" -> {
                    var id = (TaskInstanceId) args[0];
                    if (picked) throw new TaskInstanceCurrentlyExecutingException(id.getTaskName(), id.getId());
                    if (fireAt == null) throw new TaskInstanceNotFoundException(id.getTaskName(), id.getId());
                    fireAt = insertInWaiting;
                    insertInWaiting = null;
                    yield null;
                }
                default -> throw new UnsupportedOperationException(method.getName());
            };
        }

        ExecutionOperations<Void> operations(Execution execution) {
            return new ExecutionOperations<>(null, null, execution, null) {
                @Override public void stop() {
                    asItGoes.run();
                    fireAt = null;
                    picked = false;
                    onceItIsGone.run();
                }

                @Override public void remove() {
                    stop();
                }

                @Override public void reschedule(ExecutionComplete completed, Instant next) {
                    asItGoes.run();
                    fireAt = next;
                    picked = false;
                }

                @Override public void removeAndScheduleNew(SchedulableInstance<?> next) {
                    throw new UnsupportedOperationException("removeAndScheduleNew");
                }
            };
        }
    }
}
