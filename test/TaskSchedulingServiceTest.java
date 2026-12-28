import com.github.kagkarlsson.scheduler.SchedulerClient;
import com.github.kagkarlsson.scheduler.exceptions.TaskInstanceCurrentlyExecutingException;
import com.github.kagkarlsson.scheduler.exceptions.TaskInstanceNotFoundException;
import com.github.kagkarlsson.scheduler.task.TaskInstance;
import com.github.kagkarlsson.scheduler.task.TaskInstanceId;
import models.Agent;
import models.Task;
import models.TaskRun;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.db.jpa.JPA;
import play.test.Fixtures;
import services.EventLogger;
import services.TaskExecutionHandler;
import services.TaskRunRegistry;
import services.TaskSchedulingService;
import services.TaskSchedulingServiceTestHooks;
import utils.AppClock;

import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Unit tests for {@link TaskSchedulingService}'s call shape, using a
 * dynamic-proxy {@link SchedulerClient} stub injected via the
 * package-private test-supplier hook on the service.
 *
 * <p>SchedulerClient has 30+ methods most of which the service
 * doesn't call; a {@link Proxy}-based stub captures only the calls
 * we care about (schedule / cancel / reschedule) and returns sane
 * defaults for the rest, instead of forcing a brittle full
 * interface implementation.
 *
 * <p>{@code DbSchedulerBootstrapJob} skips the scheduler start in test
 * mode, so {@code DbSchedulerBootstrapJob.scheduler()} is null at
 * test method time; a stub avoids that whole problem and gives us
 * a tight contract check: did the service call the right method
 * with the right arguments?
 *
 * <p>The live-scheduler round-trip ({@code register} → row in
 * {@code scheduled_tasks} → fire → row removed) is exercised
 * end-to-end via the running prod-mode app, not in unit-test mode.
 */
class TaskSchedulingServiceTest extends TransactionalUnitTest {

    private static final Instant FIXED_NOW = Instant.parse("2020-02-29T12:00:00Z");

    private static final Clock FIXED = Clock.fixed(FIXED_NOW, ZoneOffset.UTC);

    private Agent agent;
    private RecordingSchedulerStub stub;

    @BeforeEach
    void setup() {
        Fixtures.deleteDatabase();
        agent = persistAgent();
        stub = new RecordingSchedulerStub();
        TaskSchedulingServiceTestHooks.setSchedulerClient(stub.proxy());
    }

    @AfterEach
    void tearDown() {
        TaskSchedulingServiceTestHooks.reset();
    }

    @Test
    void registerSchedulesAScheduledTaskAtItsScheduledTime() {
        var future = Instant.now().plus(Duration.ofHours(1));
        var task = persistTask(Task.Type.SCHEDULED, future, null);

        outsideTx(() -> TaskSchedulingService.register(task));

        assertEquals(1, stub.schedules.size(), "expected one schedule call");
        var s = stub.schedules.getFirst();
        assertEquals(TaskExecutionHandler.TASK_NAME, s.instance.getTaskName());
        assertEquals(task.id.toString(), s.instance.getId());
        assertEquals(future, s.when);
    }

    @Test
    void registerSchedulesAnImmediateTaskAtTheClocksInstant() {
        var task = persistTask(Task.Type.IMMEDIATE, null, null);

        outsideTx(() -> AppClock.runWith(FIXED, () -> TaskSchedulingService.register(task)));

        assertEquals(1, stub.schedules.size());
        assertEquals(FIXED_NOW, stub.schedules.getFirst().when);
    }

    @Test
    void registerSkipsTerminalStatusTask() {
        var task = persistTask(Task.Type.SCHEDULED, Instant.now().plus(Duration.ofHours(1)), null);
        task.status = Task.Status.CANCELLED;
        task.save();

        outsideTx(() -> TaskSchedulingService.register(task));
        assertTrue(stub.schedules.isEmpty(),
                "register() on a CANCELLED Task should be a no-op");
    }

    @Test
    void registerSkipsCronWithBlankExpression() {
        var task = persistTask(Task.Type.CRON, null, "");

        outsideTx(() -> TaskSchedulingService.register(task));
        assertTrue(stub.schedules.isEmpty(),
                "CRON Task with blank cronExpression should not register");
    }

    @Test
    void cancelRemovesTheRow() {
        TaskSchedulingService.cancel(42L);

        assertEquals(1, stub.cancels.size());
        var id = stub.cancels.getFirst();
        assertEquals(TaskExecutionHandler.TASK_NAME, id.getTaskName());
        assertEquals("42", id.getId());
    }

    @Test
    void cancelIsIdempotentWhenNoRowExists() {
        stub.throwNotFoundOnCancel = true;
        TaskSchedulingService.cancel(99L);  // must not throw
        assertEquals(1, stub.cancels.size());
    }

    @Test
    void cancelSwallowsCurrentlyExecutingRow() {
        stub.throwCurrentlyExecutingOnCancel = true;
        TaskSchedulingService.cancel(77L);  // must not throw — row locked mid-fire
        assertEquals(1, stub.cancels.size());
    }

    @Test
    void updateCancelsThenRegisters() {
        var future = Instant.now().plus(Duration.ofHours(2));
        var task = persistTask(Task.Type.SCHEDULED, future, null);

        outsideTx(() -> TaskSchedulingService.update(task));

        assertEquals(1, stub.cancels.size(), "update() must cancel first");
        assertEquals(1, stub.schedules.size(), "update() must then schedule");
        assertEquals(task.id.toString(), stub.cancels.getFirst().getId());
        assertEquals(task.id.toString(), stub.schedules.getFirst().instance.getId());
    }

    @Test
    void runNowReschedulesExistingRow() {
        stub.rescheduleReturns = true;

        outsideTx(() -> AppClock.runWith(FIXED, () -> TaskSchedulingService.runNow(123L)));

        assertEquals(1, stub.reschedules.size());
        var r = stub.reschedules.getFirst();
        assertEquals("123", r.instanceId.getId());
        assertEquals(FIXED_NOW, r.when, "runNow should set execution_time to the clock's instant");
        assertTrue(stub.schedules.isEmpty(), "no fresh schedule when reschedule succeeded");
    }

    @Test
    void runNowFallsThroughToRegisterWhenNoRowExists() {
        stub.rescheduleReturns = false;
        var task = persistTask(Task.Type.IMMEDIATE, null, null);

        outsideTx(() -> TaskSchedulingService.runNow(task.id));

        assertEquals(1, stub.reschedules.size(), "reschedule attempted first");
        assertEquals(1, stub.schedules.size(), "schedule fired as fallback");
        assertEquals(task.id.toString(), stub.schedules.getFirst().instance.getId());
    }

    @Test
    void runNowOnACronTaskWithNoRowSchedulesItNowNotAtItsNextCronTime() {
        stub.rescheduleReturns = false;
        var task = persistTask(Task.Type.CRON, null, "0 0 9 * * *");

        outsideTx(() -> AppClock.runWith(FIXED, () -> TaskSchedulingService.runNow(task.id)));

        assertEquals(List.of(FIXED_NOW), stub.schedules.stream().map(s -> s.when).toList());
        assertEquals(task.id.toString(), stub.schedules.getFirst().instance.getId());
    }

    @Test
    void runNowOnUnknownTaskIdIsANoopBeyondReschedule() {
        stub.rescheduleReturns = false;
        outsideTx(() -> TaskSchedulingService.runNow(999_999L));

        assertEquals(1, stub.reschedules.size());
        assertTrue(stub.schedules.isEmpty(), "no fallback schedule when Task missing");
    }

    @Test
    void runNowWhileTheLastFireIsStillDeliveringFiresOnceItsExecutionEnds() {
        stub.rescheduleExecutingTimes.set(2);
        var task = persistTask(Task.Type.CRON, null, "0 0 9 * * *");
        persistRun(task, TaskRun.Status.COMPLETED, Instant.now().minusSeconds(60));

        outsideTx(() -> TaskSchedulingService.runNow(task.id));
        var threeTries = List.of(task.id.toString(), task.id.toString(), task.id.toString());
        AwaitFixture.await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertEquals(threeTries,
                rescheduledIds(), "retried each second until the execution ended"));
        // Past the 1 s a fourth try would come after the third.
        AwaitFixture.await().during(Duration.ofMillis(1_500)).atMost(Duration.ofSeconds(5))
                .failFast("a reschedule came after the one that succeeded", () -> stub.reschedules.size() > 3)
                .untilAsserted(() -> assertEquals(threeTries, rescheduledIds(), "then no more"));
    }

    @Test
    void runNowWhileARunIsInFlightLeavesThatRunToAnswerIt() {
        stub.rescheduleExecutingTimes.set(5);
        var task = persistTask(Task.Type.CRON, null, "0 0 9 * * *");
        persistRun(task, TaskRun.Status.RUNNING, Instant.now().minusSeconds(60));
        assertTrue(TaskRunRegistry.tryClaimTask(task.id), "as its fire does before it opens the run");

        try {
            outsideTx(() -> TaskSchedulingService.runNow(task.id));

            // Past the 1 s a retry would come after the first try.
            AwaitFixture.await().during(Duration.ofMillis(1_500)).atMost(Duration.ofSeconds(5))
                    .failFast("a retry came while a run was in flight", () -> stub.reschedules.size() > 1)
                    .untilAsserted(() -> assertEquals(1, stub.reschedules.size()));
        } finally {
            TaskRunRegistry.releaseTask(task.id);
        }
    }

    @Test
    void runNowStopsRetryingOnceARunHasStartedSinceTheRequest() {
        stub.rescheduleExecutingTimes.set(100);
        var task = persistTask(Task.Type.CRON, null, "0 0 9 * * *");
        persistRun(task, TaskRun.Status.COMPLETED, Instant.now().minusSeconds(60));

        outsideTx(() -> TaskSchedulingService.runNow(task.id));
        persistRun(Task.findById(task.id), TaskRun.Status.RUNNING, Instant.now());
        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();

        // A retry that missed the run would reschedule at 1 s, then again at 2 s.
        AwaitFixture.await().during(Duration.ofMillis(2_500)).atMost(Duration.ofSeconds(6))
                .failFast("a retry fired after a run had started", () -> stub.reschedules.size() > 1)
                .untilAsserted(() -> assertEquals(1, stub.reschedules.size(),
                        "the run the finishing execution opened answers the request"));
    }

    /** The scheduler gives a dead run up 120 s after its last heartbeat, and looks for one only every 60 s. */
    @Test
    void runNowAfterACrashFiresOnceTheSchedulerGivesUpTheDeadRun() {
        TaskSchedulingServiceTestHooks.setRunNowRetryDelay(Duration.ofMillis(1));
        stub.rescheduleExecutingTimes.set(180);
        var task = persistTask(Task.Type.CRON, null, "0 0 9 * * *");
        persistRun(task, TaskRun.Status.FAILED, Instant.now().minusSeconds(60));

        outsideTx(() -> TaskSchedulingService.runNow(task.id));

        AwaitFixture.await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> assertEquals(181,
                stub.reschedules.size(), "180 tries a second apart, then the one that fires it"));
    }

    @Test
    void runNowBeforeACrashedRunIsClosedDoesNotTakeItForARunInFlight() {
        TaskSchedulingServiceTestHooks.setRunNowRetryDelay(Duration.ofMillis(1));
        stub.rescheduleExecutingTimes.set(2);
        var task = persistTask(Task.Type.CRON, null, "0 0 9 * * *");
        // RUNNING, but no fire of the task is live in this JVM: a stopped one left it.
        persistRun(task, TaskRun.Status.RUNNING, Instant.now().minusSeconds(60));

        outsideTx(() -> TaskSchedulingService.runNow(task.id));

        var id = task.id.toString();
        AwaitFixture.await().atMost(Duration.ofSeconds(10))
                .untilAsserted(() -> assertEquals(List.of(id, id, id), rescheduledIds()));
    }

    @Test
    void runNowThatGivesUpSaysThatTheRunWillNotHappen() {
        TaskSchedulingServiceTestHooks.setRunNowRetryDelay(Duration.ofMillis(1));
        stub.rescheduleExecutingTimes.set(Integer.MAX_VALUE);
        var task = persistTask(Task.Type.CRON, null, "0 0 9 * * *");
        persistRun(task, TaskRun.Status.COMPLETED, Instant.now().minusSeconds(60));
        var expected = "Task id %d run-now: its last fire had still not ended after 240 s, so it will not run now; run it again later"
                .formatted(task.id);

        EventLogger.captureMatchingForTest(
                e -> e.message().startsWith("Task id %d run-now: its last fire".formatted(task.id)),
                warnings -> {
                    outsideTx(() -> TaskSchedulingService.runNow(task.id));
                    AwaitFixture.await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> assertEquals(
                            List.of(expected), warnings.stream().map(EventLogger.Captured::message).toList()));
                });
        assertEquals(241, stub.reschedules.size());
    }

    // === Helpers ===

    private static void persistRun(Task task, TaskRun.Status status, Instant startedAt) {
        var run = new TaskRun();
        run.task = task;
        run.startedAt = startedAt;
        run.status = status;
        run.save();
    }

    private List<String> rescheduledIds() {
        return stub.reschedules.stream().map(r -> r.instanceId.getId()).toList();
    }

    /**
     * Run {@code call} with no transaction, as TaskTool does: the fixture rows commit first, and the
     * scheduler call must land before {@code call} returns rather than wait for a commit.
     */
    private static void outsideTx(Runnable call) {
        JPA.em().getTransaction().commit();
        var failure = new AtomicReference<Throwable>();
        try {
            Thread.ofVirtual().start(() -> {
                try {
                    assertFalse(JPA.isInsideTransaction(), "the call must run outside a transaction");
                    call.run();
                } catch (Throwable t) {
                    failure.set(t);
                }
            }).join();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        } finally {
            JPA.em().getTransaction().begin();
        }
        if (failure.get() instanceof Error e) throw e;
        if (failure.get() != null) throw new IllegalStateException(failure.get());
    }

    private Agent persistAgent() {
        var a = new Agent();
        a.name = "task-scheduling-test-agent";
        a.modelProvider = "test-provider";
        a.modelId = "test-model";
        a.enabled = true;
        a.save();
        return a;
    }

    // --- the "Scheduled" log reports what scheduleIfNotExists actually did -------------------

    @Test
    void registerDoesNotLogScheduledWhenARowAlreadyHoldsTheTask() {
        var task = persistTask(Task.Type.SCHEDULED, Instant.now().plus(Duration.ofHours(1)), null);
        stub.scheduleIfNotExistsReturns = false; // a row already holds this task

        var logged = new ArrayList<EventLogger.Captured>();
        outsideTx(() -> logged.addAll(EventLogger.captureForTest(() -> TaskSchedulingService.register(task))));

        assertTrue(stub.schedules.isEmpty(), "nothing was created, so nothing is recorded");
        // Paired: this message proves the log is being read, so the zero below is a real zero.
        assertEquals(1L, loggedLike(logged, "Task '" + task.name + "' already has a pending fire"),
                "the not-scheduled branch must say what happened");
        assertEquals(0L, loggedLike(logged, "Scheduled Task '" + task.name + "'"),
                "register must not log Scheduled when scheduleIfNotExists created nothing");
    }

    @Test
    void registerLogsScheduledWhenItCreatedTheRow() {
        var task = persistTask(Task.Type.SCHEDULED, Instant.now().plus(Duration.ofHours(1)), null);

        var logged = new ArrayList<EventLogger.Captured>();
        outsideTx(() -> logged.addAll(EventLogger.captureForTest(() -> TaskSchedulingService.register(task))));

        assertEquals(1L, loggedLike(logged, "Scheduled Task '" + task.name + "'"));
        assertEquals(0L, loggedLike(logged, "Task '" + task.name + "' already has a pending fire"));
    }

    private static long loggedLike(List<EventLogger.Captured> logged, String prefix) {
        return logged.stream().filter(e -> e.category().equals("task") && e.message().startsWith(prefix)).count();
    }

    private Task persistTask(Task.Type type, Instant scheduledAt, String cronExpression) {
        var t = new Task();
        t.agent = agent;
        t.name = "sched-test-" + System.nanoTime();
        t.description = "Test task for scheduling service";
        t.type = type;
        t.scheduledAt = scheduledAt;
        t.cronExpression = cronExpression;
        t.status = Task.Status.PENDING;
        t.createdAt = Instant.now();
        t.updatedAt = Instant.now();
        t.save();
        return t;
    }

    /**
     * Recording stub backed by a dynamic Proxy. Captures three method
     * calls — {@code schedule(TaskInstance, Instant)},
     * {@code cancel(TaskInstanceId)},
     * {@code reschedule(TaskInstanceId, Instant)} — that
     * TaskSchedulingService actually invokes. All other
     * SchedulerClient methods return sane defaults (null/false/0/
     * empty list) and never throw, so the service can call this
     * without worrying about which underlying method is hit.
     */
    static class RecordingSchedulerStub {
        static class ScheduleCall {
            final TaskInstance<?> instance;
            final Instant when;
            ScheduleCall(TaskInstance<?> instance, Instant when) {
                this.instance = instance;
                this.when = when;
            }
        }
        static class RescheduleCall {
            final TaskInstanceId instanceId;
            final Instant when;
            RescheduleCall(TaskInstanceId id, Instant when) {
                this.instanceId = id;
                this.when = when;
            }
        }

        final List<ScheduleCall> schedules = new ArrayList<>();
        /** What scheduleIfNotExists reports: true models an absent row, false a surviving one. */
        boolean scheduleIfNotExistsReturns = true;
        final List<TaskInstanceId> cancels = new ArrayList<>();
        // Written by the run-now retry thread too.
        final List<RescheduleCall> reschedules = new CopyOnWriteArrayList<>();
        /** How many reschedules throw as if the task's last fire were still executing. */
        final AtomicInteger rescheduleExecutingTimes = new AtomicInteger();
        boolean throwNotFoundOnCancel = false;
        boolean throwCurrentlyExecutingOnCancel = false;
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
                if (throwNotFoundOnCancel) {
                    throw new TaskInstanceNotFoundException(id.getTaskName(), id.getId());
                }
                if (throwCurrentlyExecutingOnCancel) {
                    throw new TaskInstanceCurrentlyExecutingException(id.getTaskName(), id.getId());
                }
                return null;
            }
            if ("reschedule".equals(name) && args != null && args.length == 2
                    && args[0] instanceof TaskInstanceId id
                    && args[1] instanceof Instant when) {
                reschedules.add(new RescheduleCall(id, when));
                if (rescheduleExecutingTimes.getAndUpdate(n -> Math.max(0, n - 1)) > 0) {
                    throw new TaskInstanceCurrentlyExecutingException(id.getTaskName(), id.getId());
                }
                return rescheduleReturns;
            }
            // Defaults for unhandled methods so the proxy never NPEs the caller.
            Class<?> ret = method.getReturnType();
            if (ret == boolean.class || ret == Boolean.class) return false;
            if (ret == int.class || ret == Integer.class) return 0;
            if (ret == long.class || ret == Long.class) return 0L;
            if (ret == List.class) return List.of();
            if (ret == Optional.class) return Optional.empty();
            return null;
        }
    }
}
