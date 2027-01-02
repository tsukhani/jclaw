import agents.ToolImages;
import agents.ToolRegistry;
import com.github.kagkarlsson.scheduler.SchedulerClient;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import com.sun.net.httpserver.HttpServer;
import llm.LlmResilience;
import llm.ProviderRegistry;
import llm.routing.SubscriptionUsage;
import memory.JpaMemoryStore;
import memory.MemoryStoreFactory;
import models.Agent;
import models.Task;
import models.TaskRun;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import play.db.jpa.JPA;
import play.test.Fixtures;
import play.test.FunctionalTest;
import services.AgentService;
import services.ConfigService;
import services.EventLogger;
import services.NotificationBus;
import services.TaskExecutor;
import services.TaskLifecycleEvents;
import services.TaskRunRegistry;
import services.TaskSchedulingServiceTestHooks;
import services.TaskWriteService;
import services.Tx;
import tools.TaskTool;
import utils.AppClock;
import utils.CircuitBreakers;

import java.io.IOException;
import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.IntFunction;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * JF-862: deleting a task while one of its fires is going stops that fire at its next check once the delete commits,
 * unless the fire deleted its own task, and no picture the fire saves after the delete stays in the agent's workspace,
 * even one its tool was already taking. JF-885: deleting the task's agent, or an agent above it, stops the fire too.
 * JF-944: nor does such a picture make the deleted agent's workspace again. JF-945: a fire that opens its run while the
 * delete is under way stops as well, whether the delete commits before or after the fire can be found and canceled,
 * and so does each of the deleted task's or agent's fires when the delete cannot read which lost their run.
 */
class TaskDeletedDuringItsFireTest extends FunctionalTest {

    private static final String MODEL = "jf862-model";
    private static final String SNAP = "jf862_snap";
    private static final String SEND = "jf862_send";
    private static final String WAIT = "jf885_wait";
    private static final String CLOSING = "Took two pictures.";
    private static final String NOT_SAVED = "[Tool image could not be read: it could not be saved in your workspace]";
    private static final long WAIT_SECONDS = 30;

    private final List<String> requests = new CopyOnWriteArrayList<>();
    /** The stub model's answer to its {@code n}th request, counting from 1. */
    private volatile IntFunction<String> script = n -> n <= 2 ? toolCall(n, SNAP, "{}") : reply(CLOSING);
    /** What the fire sent through {@link #SEND}, in order. */
    private final List<String> sent = new CopyOnWriteArrayList<>();
    /** What the tool was told of each picture it saved, in the order it saved them. */
    private final List<String> toolHeard = new CopyOnWriteArrayList<>();
    private final AtomicInteger snaps = new AtomicInteger();
    private final CountDownLatch snapping = new CountDownLatch(1);
    private final CountDownLatch waiting = new CountDownLatch(1);
    private final CountDownLatch released = new CountDownLatch(1);
    private HttpServer llmServer;
    private String provider;
    private Agent agent;
    /** Agents a test makes besides {@link #agent}, whose workspaces it removes. */
    private final List<String> otherAgents = new ArrayList<>();
    private byte[] png;

    @BeforeEach
    void setUp() throws IOException {
        Fixtures.deleteDatabase();
        ConfigService.clearCache();
        AuthFixture.seedAdminPassword("changeme");
        assertIsOk(POST("/api/auth/login", "application/json", """
                {"username": "admin", "password": "changeme"}
                """));
        png = ToolImagesTest.png(4, 3);
        llmServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        llmServer.createContext("/chat/completions", exchange -> {
            requests.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            LlmReplyFixture.send(exchange, script.apply(requests.size()));
        });
        llmServer.start();
        provider = "jf862-" + suffix();
        ConfigService.set("provider." + provider + ".baseUrl", "http://127.0.0.1:" + llmServer.getAddress().getPort());
        ConfigService.set("provider." + provider + ".apiKey", "sk-test");
        ConfigService.set("provider." + provider + ".models", "[{\"id\":\"" + MODEL + "\",\"name\":\"JF-862\","
                + "\"contextWindow\":100000,\"maxTokens\":4096,\"supportsVision\":true}]");
        for (var i = 0; i < 50 && ProviderRegistry.get(provider) == null; i++) ProviderRegistry.refresh();
        assertNotNull(ProviderRegistry.get(provider), "test precondition: the stub provider must register");
        ToolRegistryFixture.publishForTest(List.of(snapTool(), sendTool(), waitTool(), new TaskTool()));
        agent = Tx.run(() -> AgentService.create("jf862-" + suffix(), provider, MODEL));
    }

    @AfterEach
    void tearDown() throws IOException {
        released.countDown();
        MemoryStoreFactory.reset();
        TaskSchedulingServiceTestHooks.reset();
        TaskWriteService.failFireChecksForTest(false);
        try {
            if (llmServer != null) llmServer.stop(0);
            for (var key : new String[] {".baseUrl", ".apiKey", ".models"}) ConfigService.delete("provider." + provider + key);
            CircuitBreakers.remove(LlmResilience.breakerName(provider));
            SubscriptionUsage.clearForTest(provider);
            ProviderRegistry.refresh();
            if (agent != null) deleteTree(AgentService.workspacePath(agent.name));
            for (var name : otherAgents) deleteTree(AgentService.workspacePath(name));
        } finally {
            ToolRegistryFixture.release();
        }
    }

    @Test
    void aPictureTheToolTakesAfterTheApiDeletedItsTaskIsNotKept() throws Exception {
        var task = task();
        var fire = fire(task);
        var run = runOnceTheToolIsTakingAPicture(task);

        assertIsOk(DELETE("/api/tasks/" + task));
        released.countDown();
        fire.finish();

        assertEquals(List.of(), filesIn(agent));
        assertEquals(List.of(NOT_SAVED, "screenshot not saved: its task run was deleted"), toolHeard);
        assertEquals(0L, (long) Tx.run(() -> TaskRun.count("id = ?1", run)));
    }

    @Test
    void theApiDeleteStopsTheFireAtItsNextCheckSoTheModelIsAskedNothingMore() {
        var task = task();
        var fire = fire(task);
        var run = new AtomicReference<@Nullable Long>();

        var logged = EventLogger.captureMatchingForTest(e -> e.message().startsWith(cancelLine(run.get())), _ -> {
            try {
                run.set(runOnceTheToolIsTakingAPicture(task));
                assertIsOk(DELETE("/api/tasks/" + task));
                released.countDown();
                fire.finish();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        });

        assertEquals(1, requests.size(), "a request after the delete");
        assertEquals(1, snaps.get(), "a picture taken after the delete");
        assertEquals(List.of(cancelLine(run.get()) + "canceled: its task was deleted"),
                logged.stream().map(EventLogger.Captured::message).toList());
    }

    @Test
    void anOperatorsCancelOfTheRunIsLoggedAsTheOperatorsNotAsADelete() {
        var task = task();
        var fire = fire(task);
        var run = new AtomicReference<@Nullable Long>();

        var logged = EventLogger.captureMatchingForTest(e -> e.message().startsWith(cancelLine(run.get())), _ -> {
            try {
                run.set(runOnceTheToolIsTakingAPicture(task));
                assertIsOk(POST("/api/task-runs/" + run.get() + "/cancel"));
                released.countDown();
                fire.finish();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        });

        assertEquals(1, requests.size(), "a request after the cancel");
        assertEquals(List.of(cancelLine(run.get()) + "canceled by operator"),
                logged.stream().map(EventLogger.Captured::message).toList());
    }

    @Test
    void aFireThatDeletesItsOwnTaskGoesOnToItsNextStepsAndKeepsNoPictureItTakesAfter() throws Exception {
        released.countDown();
        var task = task();
        var name = Tx.run(() -> Task.<Task>findById(task).name);
        script = n -> switch (n) {
            case 1 -> toolCall(n, "task_manager", "{\"action\": \"deleteTask\", \"name\": \"" + name + "\"}");
            case 2 -> toolCall(n, SNAP, "{}");
            case 3 -> toolCall(n, SEND, "{\"text\": \"I deleted my task.\"}");
            default -> reply(CLOSING);
        };

        fire(task).finish();

        assertEquals(4, requests.size());
        assertEquals("Task '" + name + "' deleted.", lastMessage(requests.get(1)));
        assertEquals(List.of("I deleted my task."), sent);
        assertEquals(List.of(), filesIn(agent));
        assertEquals(List.of(NOT_SAVED, "screenshot not saved: its task run was deleted"), toolHeard);
        assertEquals(0L, (long) Tx.run(() -> Task.count("id = ?1", task)));
    }

    @Test
    void theTaskToolsDeleteStopsTheFireAndKeepsNoPictureItTakesAfter() throws Exception {
        var task = task();
        var fire = fire(task);
        runOnceTheToolIsTakingAPicture(task);
        var name = Tx.run(() -> Task.<Task>findById(task).name);

        var result = new TaskTool().execute("{\"action\": \"deleteTask\", \"name\": \"" + name + "\"}",
                Tx.run(() -> Agent.<Agent>findById(agent.id)));
        released.countDown();
        fire.finish();

        assertEquals("Task '" + name + "' deleted.", result);
        assertEquals(List.of(), filesIn(agent));
        assertEquals(List.of(NOT_SAVED, "screenshot not saved: its task run was deleted"), toolHeard);
        assertEquals(1, requests.size(), "a request after the delete");
        assertEquals(1, snaps.get(), "a picture taken after the delete");
    }

    @Test
    void aDeleteThatRollsBackLeavesTheFireToFinishAndKeepsEveryPictureItTakes() throws Exception {
        var task = task();
        var fire = fire(task);
        var run = runOnceTheToolIsTakingAPicture(task);

        var thrown = assertThrows(IllegalStateException.class, () -> Tx.run(() -> {
            TaskWriteService.deleteWithHistory(Task.findById(task));
            throw new IllegalStateException("rolled back");
        }));
        released.countDown();
        fire.finish();

        assertEquals("rolled back", thrown.getMessage());
        assertEquals(3, requests.size());
        assertEquals(2, snaps.get());
        var files = filesIn(agent);
        assertEquals(3, files.size(), files.toString());
        var tag = Pattern.quote("-t" + run);
        assertTrue(Pattern.matches(Pattern.quote(ToolImages.FOLDER + "/jf862-snap-") + "\\d{13}-\\d+" + tag + "\\.png",
                files.getFirst()), files.toString());
        assertTrue(Pattern.matches(Pattern.quote(ToolImages.FOLDER + "/jf862-snap-") + "\\d{13}-\\d+" + tag + "\\.png",
                files.get(1)), files.toString());
        assertTrue(Pattern.matches(Pattern.quote(ToolImages.FOLDER + "/screenshot-") + "\\d{13}" + tag + "\\.png",
                files.get(2)), files.toString());
        assertEquals(3, toolHeard.size(), toolHeard.toString());
        assertEquals("screenshot saved", toolHeard.get(1));
        assertEquals(Set.of(ToolImages.fileLine(files.getFirst()), ToolImages.fileLine(files.get(1))),
                Set.of(toolHeard.getFirst(), toolHeard.get(2)));
        assertEquals(List.of(TaskRun.Status.COMPLETED.name(), CLOSING), Tx.run(() -> {
            TaskRun closed = TaskRun.findById(run);
            return List.of(closed.status.name(), closed.outputSummary);
        }));
    }

    @Test
    void deletingTheAgentStopsItsTasksFireSoTheModelIsAskedNothingMoreAndItsWorkspaceIsNotMadeAgain() {
        script = n -> switch (n) {
            case 1 -> toolCall(n, WAIT, "{}");
            case 2 -> toolCall(n, SNAP, "{}");
            default -> reply(CLOSING);
        };
        var task = task();
        var workspace = AgentService.workspacePath(agent.name);
        assertTrue(Files.isDirectory(workspace), "test precondition: the agent has a workspace");
        var fire = fire(task);
        var run = new AtomicReference<@Nullable Long>();

        var logged = EventLogger.captureMatchingForTest(e -> e.message().startsWith(cancelLine(run.get())), _ -> {
            try {
                run.set(runOnceTheToolIsWaiting(task));
                assertIsOk(DELETE("/api/agents/" + agent.id));
                released.countDown();
                fire.finish();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        });

        assertEquals(1, requests.size(), "a request after the delete");
        assertEquals(0, snaps.get(), "a picture taken after the delete");
        assertFalse(Files.exists(workspace), "the deleted agent's workspace was made again");
        assertEquals(List.of(cancelLine(run.get()) + "canceled: its task was deleted"),
                logged.stream().map(EventLogger.Captured::message).toList());
    }

    @Test
    void aPictureTheToolTakesAfterTheApiDeletedItsAgentIsRefusedAndDoesNotMakeTheWorkspaceAgain() throws Exception {
        var task = task();
        var workspace = AgentService.workspacePath(agent.name);
        var fire = fire(task);
        runOnceTheToolIsTakingAPicture(task);

        assertIsOk(DELETE("/api/agents/" + agent.id));
        assertFalse(Files.exists(workspace), "the delete left the workspace");
        released.countDown();
        fire.finish();

        assertEquals(List.of(NOT_SAVED, "screenshot not saved: its task run was deleted"), toolHeard);
        assertFalse(Files.exists(workspace), "the deleted agent's workspace was made again");
    }

    @Test
    void anAgentsDeleteCancelsItsOwnAndItsSubagentsFiresOnceItCommitsAndNoOtherAgentsFire() {
        var runs = List.of(runningRunOf(agent.id), runningRunOf(subagent().id), runningRunOf(otherAgent().id));
        runs.forEach(TaskDeletedDuringItsFireTest::register);
        try {
            var duringTheDelete = Tx.run(() -> {
                AgentService.delete(Agent.findById(agent.id));
                return cancelled(runs);
            });

            assertEquals(List.of(false, false, false), duringTheDelete);
            assertEquals(List.of(true, true, false), cancelled(runs));
        } finally {
            runs.forEach(TaskRunRegistry::unregister);
        }
    }

    @Test
    void anAgentsDeleteThatRollsBackCancelsNoneOfItsFires() {
        var run = runningRunOf(agent.id);
        register(run);
        try {
            var thrown = assertThrows(IllegalStateException.class, () -> Tx.run(() -> {
                AgentService.delete(Agent.findById(agent.id));
                throw new IllegalStateException("rolled back");
            }));

            assertEquals("rolled back", thrown.getMessage());
            assertFalse(TaskRunRegistry.isCancelled(run));
            assertEquals(1L, (long) Tx.run(() -> TaskRun.count("id = ?1", run)));
        } finally {
            TaskRunRegistry.unregister(run);
        }
    }

    @Test
    void aFireThatOpensItsRunWhileItsAgentIsBeingDeletedStopsAtItsNextCheckOnceTheDeleteCommits() {
        script = n -> toolCall(n, n == 1 ? WAIT : SNAP, "{}");
        var task = task();
        var workspace = AgentService.workspacePath(agent.name);
        var opened = new AtomicReference<@Nullable OpenedFire>();
        MemoryStoreFactory.setForTest(new JpaMemoryStore(false, false) {
            @Override public int deleteAll(String agentId) {
                opened.set(openedFire(task));
                return super.deleteAll(agentId);
            }
        });

        var logged = cancelsLogged(() -> opened.get().run(), () -> {
            assertIsOk(DELETE("/api/agents/" + agent.id));
            released.countDown();
            opened.get().fire().finish();
        });

        assertEquals(1, requests.size(), "a request after the delete");
        assertEquals(0, snaps.get(), "a picture taken after the delete");
        assertEquals(List.of("canceled: its task was deleted"), logged);
        assertEquals(0L, (long) Tx.run(() -> TaskRun.count("id = ?1", opened.get().run())));
        assertFalse(Files.exists(workspace), "the deleted agent's workspace was made again");
    }

    @Test
    void aFireThatOpensItsRunWhileItsTaskIsBeingDeletedStopsAtItsNextCheckOnceTheDeleteCommits() {
        script = n -> toolCall(n, n == 1 ? WAIT : SNAP, "{}");
        var task = task();
        var opened = new AtomicReference<@Nullable OpenedFire>();
        // The delete takes its schedule away between deleting the task's runs and the task.
        TaskSchedulingServiceTestHooks.setSchedulerClient(schedulerRunningOnCancel(() -> opened.set(openedFire(task))));

        var logged = cancelsLogged(() -> opened.get().run(), () -> {
            assertIsOk(DELETE("/api/tasks/" + task));
            released.countDown();
            opened.get().fire().finish();
        });

        assertEquals(1, requests.size(), "a request after the delete");
        assertEquals(0, snaps.get(), "a picture taken after the delete");
        assertEquals(List.of("canceled: its task was deleted"), logged);
        assertEquals(0L, (long) Tx.run(() -> TaskRun.count("id = ?1", opened.get().run())));
    }

    @Test
    void aFireWhoseAgentIsDeletedBeforeTheDeleteCanFindItAsksTheModelNothing() {
        var task = task();
        var workspace = AgentService.workspacePath(agent.name);

        var logged = cancelsOfAFireOvertakenBy(task, () -> assertIsOk(DELETE("/api/agents/" + agent.id)));

        assertEquals(List.of("canceled: its task was deleted"), logged);
        assertEquals(List.of(), requests);
        assertEquals(0L, (long) Tx.run(() -> TaskRun.count("task.id = ?1", task)));
        assertFalse(Files.exists(workspace), "the deleted agent's workspace was made again");
    }

    @Test
    void aFireWhoseTaskIsDeletedBeforeTheDeleteCanFindItAsksTheModelNothing() {
        var task = task();

        var logged = cancelsOfAFireOvertakenBy(task, () -> assertIsOk(DELETE("/api/tasks/" + task)));

        assertEquals(List.of("canceled: its task was deleted"), logged);
        assertEquals(List.of(), requests);
        assertEquals(0L, (long) Tx.run(() -> TaskRun.count("task.id = ?1", task)));
    }

    /** The delete has the run's row when the fire comes to close it, and commits as the fire waits (JF-1828). */
    @Test
    void aReminderWhoseTaskIsDeletedAsItsRunIsClosedEndsAndDeliversNothing() throws Exception {
        var task = task();
        Tx.run(() -> {
            Task reminder = Task.findById(task);
            reminder.payloadType = "reminder";
            reminder.delivery = "web:1";
            reminder.save();
        });
        var deleting = new AtomicReference<@Nullable CompletableFuture<Boolean>>();

        var logged = EventLogger.captureMatchingForTest(e -> e.category().startsWith("TASK_"),
                _ -> finish(fire(task, () -> {}, () -> deleting.set(deleteOnceTheFireWaitsForIt(task)))));

        assertTrue(Objects.requireNonNull(deleting.get()).get(WAIT_SECONDS, TimeUnit.SECONDS));
        assertEquals(List.of("TASK_STARTED"), logged.stream().map(EventLogger.Captured::category).toList());
        assertEquals(0L, (long) Tx.run(() -> TaskRun.count("task.id = ?1", task)));
    }

    /** Returns once the delete has written its rows, which it commits only when another session waits for one. */
    private static CompletableFuture<Boolean> deleteOnceTheFireWaitsForIt(Long taskId) {
        var written = new CountDownLatch(1);
        var delete = RaceFixture.fork(() -> Tx.run(() -> {
            TaskWriteService.deleteWithHistory(Task.findById(taskId));
            JPA.em().flush();
            written.countDown();
            RaceFixture.awaitASessionWaitingOnThisTransaction();
            return true;
        }));
        RaceFixture.awaitLatch(written);
        return delete;
    }

    @Test
    void aFireWhoseTaskIsDeletedAsItLogsItsStartAsksTheModelNothingAndIsLoggedOnlyAsCanceled() {
        var task = task();
        var started = "Task '" + Tx.run(() -> Task.<Task>findById(task).name) + "' fire started";
        var run = new AtomicReference<@Nullable Long>();

        // The fire logs its start between the check of its run and its next read of its task.
        var logged = EventLogger.captureMatchingForTest(e -> {
            if (e.message().startsWith(started)) {
                run.set(runOf(task));
                Tx.run(() -> TaskWriteService.deleteWithHistory(Task.findById(task)));
            }
            return e.message().startsWith(cancelLine(run.get()))
                    || e.message().startsWith("TaskExecutor.runTask: Task id " + task + " ");
        }, _ -> finish(fire(task)));

        assertEquals(List.of(cancelLine(run.get()) + "canceled: its task was deleted"),
                logged.stream().map(EventLogger.Captured::message).toList());
        assertEquals(List.of(), requests);
        assertEquals(0L, (long) Tx.run(() -> TaskRun.count("id = ?1", run.get())));
    }

    @Test
    void aFireThatCannotReadWhetherItsRunIsThereCancelsItselfAndAsksTheModelNothing() {
        var task = task();
        var run = new AtomicReference<@Nullable Long>();
        var inFlight = new AtomicReference<@Nullable Boolean>();
        var announced = new CopyOnWriteArrayList<String>();
        var unsubscribe = NotificationBus.subscribeEvents((type, data) -> {
            if (type.startsWith("task.") && task.equals(data.get("taskId"))) announced.add(type);
        });
        List<EventLogger.Captured> logged;
        try {
            logged = EventLogger.captureMatchingForTest(e -> e.message().startsWith(cancelLine(run.get())), _ ->
                    finish(fire(task, () -> run.set(runOf(task)), () -> {
                        inFlight.set(TaskRunRegistry.activeRunIds().contains(run.get()));
                        JPA.em().createNativeQuery("SELECT * FROM task_run_unreadable_in_test").getResultList();
                    })));
            AwaitFixture.await().untilAsserted(
                    () -> assertEquals(List.of(TaskLifecycleEvents.BUS_RUN_CANCELLED), announced));
        } finally {
            unsubscribe.run();
        }

        // A read before the fire can be found and canceled would miss a delete that commits between the two.
        assertTrue(inFlight.get(), "the run was read before the fire was registered");
        assertEquals(List.of(), requests);
        assertEquals(1, logged.size(), logged.toString());
        assertEquals("WARN", logged.getFirst().level());
        assertTrue(logged.getFirst().message().startsWith(cancelLine(run.get())
                + "canceled: could not check that its task still exists: "), logged.toString());
        assertEquals(List.of("CANCELLED", "Canceled: could not check that its task still exists", "PENDING"),
                Tx.run(() -> {
                    TaskRun closed = TaskRun.findById(run.get());
                    return List.of(closed.status.name(), closed.outputSummary, closed.task.status.name());
                }));
        assertFalse(TaskRunRegistry.activeRunIds().contains(run.get()), "the fire is still listed as running");
    }

    @ParameterizedTest(name = "{displayName} [the check unreadable: {0}]")
    @ValueSource(booleans = {false, true})
    void aFireThatDeletedItsOwnTaskIsCanceledByNoOtherDeleteButItsAgents(boolean unreadable) {
        TaskWriteService.failFireChecksForTest(unreadable);
        var other = otherAgent();
        var run = runningRunOf(agent.id);
        var task = taskOf(run);
        var otherTask = taskOf(runningRunOf(agent.id));
        register(run);
        try {
            var cancelled = new ArrayList<Boolean>();
            Tx.run(() -> TaskWriteService.deleteWithHistory(Task.findById(task), run));
            cancelled.add(TaskRunRegistry.isCancelled(run));
            Tx.run(() -> TaskWriteService.deleteWithHistory(Task.findById(otherTask)));
            cancelled.add(TaskRunRegistry.isCancelled(run));
            Tx.run(() -> AgentService.delete(Agent.findById(other.id)));
            cancelled.add(TaskRunRegistry.isCancelled(run));
            Tx.run(() -> AgentService.delete(Agent.findById(agent.id)));
            cancelled.add(TaskRunRegistry.isCancelled(run));

            assertEquals(List.of(false, false, false, true), cancelled);
        } finally {
            TaskRunRegistry.unregister(run);
        }
    }

    @ParameterizedTest(name = "{displayName} [the check unreadable: {0}]")
    @ValueSource(booleans = {false, true})
    void aFireThatDeletedAnotherTaskIsCanceledWhenItsOwnIsDeleted(boolean unreadable) {
        TaskWriteService.failFireChecksForTest(unreadable);
        var run = runningRunOf(agent.id);
        var task = taskOf(run);
        var otherTask = taskOf(runningRunOf(agent.id));
        register(run);
        try {
            Tx.run(() -> TaskWriteService.deleteWithHistory(Task.findById(otherTask), run));
            assertFalse(TaskRunRegistry.isCancelled(run), "canceled by the other task's delete");

            Tx.run(() -> TaskWriteService.deleteWithHistory(Task.findById(task)));
            assertTrue(TaskRunRegistry.isCancelled(run), "not canceled by its own task's delete");
        } finally {
            TaskRunRegistry.unregister(run);
        }
    }

    @ParameterizedTest(name = "{displayName} [the check unreadable: {0}]")
    @ValueSource(booleans = {false, true})
    void aFireWhoseDeleteOfItsOwnTaskRolledBackIsCanceledByTheNextDeleteOfIt(boolean unreadable) {
        TaskWriteService.failFireChecksForTest(unreadable);
        var run = runningRunOf(agent.id);
        var task = taskOf(run);
        register(run);
        try {
            var thrown = assertThrows(IllegalStateException.class, () -> Tx.run(() -> {
                TaskWriteService.deleteWithHistory(Task.findById(task), run);
                throw new IllegalStateException("rolled back");
            }));
            assertEquals("rolled back", thrown.getMessage());
            assertFalse(TaskRunRegistry.isCancelled(run), "canceled by the delete that rolled back");

            Tx.run(() -> TaskWriteService.deleteWithHistory(Task.findById(task)));
            assertTrue(TaskRunRegistry.isCancelled(run), "not canceled by the delete that committed");
        } finally {
            TaskRunRegistry.unregister(run);
        }
    }

    @Test
    void aFireWhoseDeleteOfItsOwnTaskLostToAnotherDeleteOfItIsCanceled() throws Exception {
        var run = runningRunOf(agent.id);
        var task = taskOf(run);
        var ownDelete = new AtomicReference<@Nullable Thread>();
        var failure = new AtomicReference<@Nullable Throwable>();
        register(run);
        TaskSchedulingServiceTestHooks.setSchedulerClient(schedulerRunningOnCancel(() -> {
            if (ownDelete.get() != null) return;
            ownDelete.set(Thread.ofVirtual().start(() -> {
                try {
                    Tx.run(() -> TaskWriteService.deleteWithHistory(Task.findById(task), run));
                } catch (RuntimeException e) {
                    failure.set(e);
                }
            }));
            AwaitFixture.await().untilAsserted(() -> assertEquals(agent.id, ownTaskDeleteAgent(run)));
        }));
        try {
            Tx.run(() -> TaskWriteService.deleteWithHistory(Task.findById(task)));

            assertTrue(ownDelete.get().join(Duration.ofSeconds(WAIT_SECONDS)), "the fire's delete did not end");
            assertNotNull(failure.get(), "test precondition: the fire's delete must lose to the other");
            assertTrue(TaskRunRegistry.isCancelled(run), "the fire goes on for a task another delete took");
        } finally {
            TaskRunRegistry.unregister(run);
        }
    }

    @Test
    void anAgentsDeleteThatCannotReadWhichFiresLostTheirRunStillCancelsItsAgentsAndRemovesTheWorkspace() {
        script = n -> toolCall(n, n == 1 ? WAIT : SNAP, "{}");
        var child = subagent();
        var other = otherAgent();
        var childsRun = runningRunOf(child.id);
        var othersRun = runningRunOf(other.id);
        var runs = List.of(childsRun, othersRun);
        var task = task();
        var workspace = AgentService.workspacePath(agent.name);
        var opened = new AtomicReference<@Nullable OpenedFire>();
        // A fire that opens its run during the delete, which no list of the agent's runs taken by then holds.
        MemoryStoreFactory.setForTest(new JpaMemoryStore(false, false) {
            @Override public int deleteAll(String agentId) {
                if (opened.get() == null) opened.set(openedFire(task));
                return super.deleteAll(agentId);
            }
        });
        runs.forEach(TaskDeletedDuringItsFireTest::register);
        TaskWriteService.failFireChecksForTest(true);
        try {
            var logged = new AtomicReference<List<String>>(List.of());
            var warned = unreadChecksLogged(() -> logged.set(cancelsLogged(() -> opened.get().run(), () -> {
                assertIsOk(DELETE("/api/agents/" + agent.id));
                released.countDown();
                opened.get().fire().finish();
            })));

            assertEquals(1, requests.size(), "a request after the delete");
            assertEquals(0, snaps.get(), "a picture taken after the delete");
            assertEquals(List.of("canceled: its task was deleted"), logged.get());
            assertEquals(List.of(true, false), cancelled(runs), "its subagent's fire, another agent's fire");
            assertFalse(Files.exists(workspace), "the delete left the workspace");
            assertUnreadCheckCanceled(2, warned);
        } finally {
            runs.forEach(TaskRunRegistry::unregister);
        }
    }

    @Test
    void aTasksDeleteThatCannotReadWhichFiresLostTheirRunStillCancelsItsOwnAndNoOtherTasks() {
        script = n -> toolCall(n, n == 1 ? WAIT : SNAP, "{}");
        var otherTasksRun = runningRunOf(agent.id);
        var task = task();
        var fire = fire(task);
        var run = new AtomicReference<@Nullable Long>();
        register(otherTasksRun);
        TaskWriteService.failFireChecksForTest(true);
        try {
            var logged = new AtomicReference<List<String>>(List.of());
            var warned = unreadChecksLogged(() -> logged.set(cancelsLogged(run::get, () -> {
                run.set(runOnceTheToolIsWaiting(task));
                assertIsOk(DELETE("/api/tasks/" + task));
                released.countDown();
                fire.finish();
            })));

            assertEquals(1, requests.size(), "a request after the delete");
            assertEquals(0, snaps.get(), "a picture taken after the delete");
            assertEquals(List.of("canceled: its task was deleted"), logged.get());
            assertFalse(TaskRunRegistry.isCancelled(otherTasksRun), "canceled the same agent's other fire");
            assertUnreadCheckCanceled(1, warned);
        } finally {
            TaskRunRegistry.unregister(otherTasksRun);
        }
    }

    // --- helpers ---

    private record OpenedFire(Fire fire, Long run) {}

    /** A fire of {@code taskId} at work in its {@link #WAIT} tool, for a hook that runs inside a delete's transaction. */
    private OpenedFire openedFire(Long taskId) {
        var fire = fire(taskId);
        try {
            assertTrue(waiting.await(WAIT_SECONDS, TimeUnit.SECONDS), "the fire never called its tool");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
        return new OpenedFire(fire, runOf(taskId));
    }

    /**
     * What a fire of {@code taskId} logged of its cancel when {@code delete} committed once its run was open and before
     * it was registered, so that no delete could find it.
     */
    private static List<String> cancelsOfAFireOvertakenBy(Long taskId, Runnable delete) {
        var run = new AtomicReference<@Nullable Long>();
        var open = new CountDownLatch(1);
        var deleted = new CountDownLatch(1);
        return cancelsLogged(run::get, () -> {
            var fire = fire(taskId, () -> {
                run.set(runOf(taskId));
                open.countDown();
                awaitUnchecked(deleted);
            }, () -> {});
            assertTrue(open.await(WAIT_SECONDS, TimeUnit.SECONDS), "the fire never opened its run");
            delete.run();
            deleted.countDown();
            fire.finish();
        });
    }

    private interface Body {
        void run() throws InterruptedException;
    }

    /** What the fire of {@code run} logs of its cancel while {@code body} runs, each without how its line begins. */
    private static List<String> cancelsLogged(Supplier<@Nullable Long> run, Body body) {
        var logged = EventLogger.captureMatchingForTest(e -> e.message().startsWith("TaskExecutor.runTask: task run "), _ -> {
            try {
                body.run();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        });
        var begins = cancelLine(run.get());
        return logged.stream().map(EventLogger.Captured::message).filter(m -> m.startsWith(begins))
                .map(m -> m.substring(begins.length())).toList();
    }

    /** What a delete that could not read which fires lost their run logs of it while {@code body} runs. */
    private static List<EventLogger.Captured> unreadChecksLogged(Runnable body) {
        return EventLogger.captureMatchingForTest(
                e -> e.message().startsWith("Could not read which running task fires lost their run"), _ -> body.run());
    }

    private static void assertUnreadCheckCanceled(int fires, List<EventLogger.Captured> logged) {
        assertEquals(List.of("WARN"), logged.stream().map(EventLogger.Captured::level).toList(), logged.toString());
        assertTrue(logged.getFirst().message().startsWith("Could not read which running task fires lost their run to a "
                + "delete; canceled the " + fires + " known to be of what it deleted: "), logged.toString());
    }

    private static void awaitUnchecked(CountDownLatch latch) {
        try {
            if (!latch.await(WAIT_SECONDS, TimeUnit.SECONDS)) throw new IllegalStateException("never released");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private static void finish(Fire fire) {
        try {
            fire.finish();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    /** A scheduler client that runs {@code during} as a task's row is taken off the schedule, and does nothing else. */
    private static SchedulerClient schedulerRunningOnCancel(Runnable during) {
        return (SchedulerClient) Proxy.newProxyInstance(SchedulerClient.class.getClassLoader(),
                new Class<?>[] {SchedulerClient.class}, (_, method, _) -> {
                    if ("cancel".equals(method.getName())) during.run();
                    return null;
                });
    }

    /** The run of {@code taskId}, read apart from the caller's transaction, whose session must not hold it. */
    private static Long runOf(Long taskId) {
        return Tx.inOwnTransaction(() -> TaskRun.find("task.id = ?1", taskId).<TaskRun>first().id);
    }

    private static @Nullable Object ownTaskDeleteAgent(Long runId) throws ReflectiveOperationException {
        var noted = TaskRunRegistry.class.getDeclaredMethod("ownTaskDeleteAgent", Long.class);
        noted.setAccessible(true);
        return noted.invoke(null, runId);
    }

    private static Long taskOf(Long runId) {
        return Tx.run(() -> TaskRun.<TaskRun>findById(runId).task.id);
    }

    /**
     * Takes a picture as an MCP tool saves one and, the first time, a screenshot as the screenshot tools write one; the
     * first call waits until the test releases it, so the test can delete the task while the tool is at work.
     */
    private ToolRegistry.Tool snapTool() {
        return new ToolRegistry.Tool() {
            @Override public String name() { return SNAP; }
            @Override public String description() { return "Takes a picture."; }
            @Override public Map<String, Object> parameters() {
                return Map.of("type", "object", "properties", Map.of());
            }
            @Override public String execute(String argsJson, Agent caller) {
                var first = snaps.incrementAndGet() == 1;
                if (first) {
                    snapping.countDown();
                    awaitRelease();
                }
                toolHeard.addAll(ToolImages.save(caller, "jf862-snap", png, "image/png").lines());
                if (first) {
                    try {
                        ToolImages.write(caller.name, ToolImages.screenshotFile(), png);
                        toolHeard.add("screenshot saved");
                    } catch (IOException e) {
                        toolHeard.add("screenshot not saved: " + e.getMessage());
                    }
                }
                return "Took a picture.";
            }
        };
    }

    /** Waits, saving nothing, until the test releases it, so the test can delete while the fire is in a tool. */
    private ToolRegistry.Tool waitTool() {
        return new ToolRegistry.Tool() {
            @Override public String name() { return WAIT; }
            @Override public String description() { return "Waits."; }
            @Override public Map<String, Object> parameters() {
                return Map.of("type", "object", "properties", Map.of());
            }
            @Override public String execute(String argsJson, Agent caller) {
                waiting.countDown();
                awaitRelease();
                return "Waited.";
            }
        };
    }

    /** Records the text it is given, as a tool that sends a message would send it. */
    private ToolRegistry.Tool sendTool() {
        return new ToolRegistry.Tool() {
            @Override public String name() { return SEND; }
            @Override public String description() { return "Sends a message."; }
            @Override public Map<String, Object> parameters() {
                return Map.of("type", "object", "properties", Map.of("text", Map.of("type", "string")),
                        "required", List.of("text"));
            }
            @Override public String execute(String argsJson, Agent caller) {
                sent.add(JsonParser.parseString(argsJson).getAsJsonObject().get("text").getAsString());
                return "Sent.";
            }
        };
    }

    /** A new subagent of {@link #agent}. */
    private Agent subagent() {
        var made = Tx.run(() -> {
            var child = AgentService.create("jf885-child-" + suffix(), provider, MODEL);
            child.parentAgent = Agent.findById(agent.id);
            child.save();
            return child;
        });
        otherAgents.add(made.name);
        return made;
    }

    /** A new agent that is neither above nor below {@link #agent}. */
    private Agent otherAgent() {
        var made = Tx.run(() -> AgentService.create("jf885-other-" + suffix(), provider, MODEL));
        otherAgents.add(made.name);
        return made;
    }

    private void awaitRelease() {
        awaitUnchecked(released);
    }

    private Long task() {
        return Tx.run(() -> {
            var task = new Task();
            task.agent = Agent.findById(agent.id);
            task.name = "jf862-task-" + suffix();
            task.description = "Take two pictures.";
            task.type = Task.Type.IMMEDIATE;
            task.status = Task.Status.PENDING;
            task.scheduledAt = AppClock.now();
            task.save();
            return task.id;
        });
    }

    /** A fire of {@code taskId} on a thread of its own, as db-scheduler runs one. */
    private static Fire fire(Long taskId) {
        return fire(taskId, () -> {}, () -> {});
    }

    /** {@link #fire(Long)} with the hooks {@link TaskExecutor#callWithRunCheckHooksForTest} takes. */
    private static Fire fire(Long taskId, Runnable beforeRegister, Runnable beforeRead) {
        var task = Tx.run(() -> Task.<Task>findById(taskId));
        var failure = new AtomicReference<@Nullable Throwable>();
        var thread = Thread.ofVirtual().start(() -> {
            try {
                TaskExecutor.callWithRunCheckHooksForTest(beforeRegister, beforeRead, () -> TaskExecutor.runTask(task));
            } catch (RuntimeException | Error e) {
                failure.set(e);
            }
        });
        return new Fire(thread, failure);
    }

    private record Fire(Thread thread, AtomicReference<@Nullable Throwable> failure) {
        void finish() throws InterruptedException {
            assertTrue(thread.join(Duration.ofSeconds(WAIT_SECONDS)), "the fire did not end");
            var thrown = failure.get();
            if (thrown != null) throw new AssertionError("the fire threw", thrown);
        }
    }

    /** The fire's run, once its tool has started on the first picture. */
    private Long runOnceTheToolIsTakingAPicture(Long taskId) throws InterruptedException {
        assertTrue(snapping.await(WAIT_SECONDS, TimeUnit.SECONDS), "the fire never called its tool");
        return Tx.run(() -> TaskRun.find("task.id = ?1", taskId).<TaskRun>first().id);
    }

    /** The fire's run, once it has started its {@link #WAIT} tool. */
    private Long runOnceTheToolIsWaiting(Long taskId) throws InterruptedException {
        assertTrue(waiting.await(WAIT_SECONDS, TimeUnit.SECONDS), "the fire never called its tool");
        return Tx.run(() -> TaskRun.find("task.id = ?1", taskId).<TaskRun>first().id);
    }

    /** A RUNNING run of a new task of agent {@code agentId}, as a fire opens one. */
    private static Long runningRunOf(Long agentId) {
        return Tx.run(() -> {
            var task = new Task();
            task.agent = Agent.findById(agentId);
            task.name = "jf885-task-" + suffix();
            task.description = "Run.";
            task.type = Task.Type.IMMEDIATE;
            task.status = Task.Status.RUNNING;
            task.scheduledAt = AppClock.now();
            task.save();
            var run = new TaskRun();
            run.task = task;
            run.startedAt = AppClock.now();
            run.status = TaskRun.Status.RUNNING;
            run.save();
            return run.id;
        });
    }

    /** Puts {@code runId} in flight, as its fire does. */
    private static void register(Long runId) {
        var task = Tx.run(() -> TaskRun.<TaskRun>findById(runId).task);
        TaskRunRegistry.register(runId, task.id, task.agent.id);
    }

    private static List<Boolean> cancelled(List<Long> runs) {
        return runs.stream().map(TaskRunRegistry::isCancelled).toList();
    }

    private static String toolCall(int call, String tool, String argsJson) {
        return """
                {"choices":[{"index":0,"message":{"role":"assistant","content":"","tool_calls":[
                {"id":"call_%d","type":"function","function":{"name":"%s","arguments":%s}}]},
                "finish_reason":"tool_calls"}],
                "usage":{"prompt_tokens":100,"completion_tokens":5,"total_tokens":105}}"""
                .formatted(call, tool, new JsonPrimitive(argsJson));
    }

    /** The content of the last message in chat completion request {@code body}. */
    private static String lastMessage(String body) {
        var messages = JsonParser.parseString(body).getAsJsonObject().getAsJsonArray("messages");
        return messages.get(messages.size() - 1).getAsJsonObject().get("content").getAsString();
    }

    /** How the fire's log line on its cancel begins. */
    private static String cancelLine(@Nullable Long run) {
        return "TaskExecutor.runTask: task run " + run + " ";
    }

    private static String reply(String content) {
        return """
                {"choices":[{"index":0,"message":{"role":"assistant","content":"%s"},"finish_reason":"stop"}],
                "usage":{"prompt_tokens":120,"completion_tokens":4,"total_tokens":124}}""".formatted(content);
    }

    private static String suffix() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    /** What is in the agent's tool-images folder, as paths in its workspace, sorted. */
    private static List<String> filesIn(Agent agent) throws IOException {
        var folder = AgentService.workspacePath(agent.name).resolve(ToolImages.FOLDER);
        if (!Files.isDirectory(folder)) return List.of();
        try (var files = Files.list(folder)) {
            return files.map(f -> ToolImages.FOLDER + "/" + f.getFileName()).sorted().toList();
        }
    }

    private static void deleteTree(Path dir) throws IOException {
        if (!Files.exists(dir)) return;
        try (var paths = Files.walk(dir)) {
            for (var p : paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
        }
    }
}
