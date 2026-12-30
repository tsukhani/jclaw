import agents.ToolContext;
import agents.ToolImages;
import jobs.TaskCleanupJob;
import models.Agent;
import models.Task;
import models.TaskRun;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.db.jpa.JPA;
import play.test.Fixtures;
import play.test.FunctionalTest;
import services.AgentService;
import services.ConfigService;
import services.ConversationService;
import services.EventLogger;
import services.NotificationBus;
import services.TaskExecutor;
import services.TaskLifecycleEvents;
import services.TaskWriteService;
import services.Tx;
import tools.TaskTool;
import utils.AppClock;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;
import java.util.stream.IntStream;

/**
 * JF-854: an image a tool saved in a task run's turn goes when that task run is deleted, by every route that deletes
 * one, and at no other time, as JF-848 has a conversation's go with the conversation. JF-862: one saved after its task
 * run was deleted is not kept.
 */
class ToolImageTaskRunDeletionTest extends FunctionalTest {

    /** A distinct millisecond for each screenshot, so two never share a name. */
    private static final AtomicLong SHOT_TIME = new AtomicLong(1_700_000_000_000L);

    private final List<String> agentNames = new ArrayList<>();

    @BeforeEach
    void setup() {
        Fixtures.deleteDatabase();
        ConfigService.clearCache();
        AuthFixture.seedAdminPassword("changeme");
        assertIsOk(POST("/api/auth/login", "application/json", """
                {"username": "admin", "password": "changeme"}
                """));
    }

    @AfterEach
    void deleteWorkspaces() throws IOException {
        for (var name : agentNames) deleteTree(AgentService.workspacePath(name));
    }

    @Test
    void deletingATaskDeletesTheImagesOfEachOfItsRunsAndNothingElse() throws IOException {
        var agent = agent();
        var deleted = task(agent, Task.Status.COMPLETED);
        var kept = task(agent, Task.Status.COMPLETED);
        var first = run(deleted, TaskRun.Status.COMPLETED, 0);
        var second = run(deleted, TaskRun.Status.FAILED, 1);
        var keptRun = run(kept, TaskRun.Status.COMPLETED, 0);
        savedImage(agent, first);
        screenshot(agent, first);
        savedImage(agent, second);
        var keptImage = savedImage(agent, keptRun);
        var keptShot = screenshot(agent, keptRun);
        var untagged = savedImage(agent, null);
        var conversation = Tx.run(() -> ConversationService.create(Agent.findById(agent.id), "web", "peer").id);
        var png = ToolImagesTest.png(4, 3);
        var conversationImage = ToolContext.withConversation(conversation,
                () -> ToolImages.save(agent, "shots-snap", png, "image/png")).images().getFirst().file();
        var workspace = AgentService.workspacePath(agent.name);
        Files.writeString(workspace.resolve(ToolImages.FOLDER).resolve("notes.txt"), "the agent's own");
        Files.writeString(workspace.resolve("screenshot-1700000000000-t" + first + ".png"), "a file at the top");

        var response = DELETE("/api/tasks/" + deleted);

        assertIsOk(response);
        assertEquals("{\"status\":\"deleted\",\"id\":" + deleted + "}", getContent(response));
        assertEquals(sorted(List.of(keptImage, keptShot, untagged, conversationImage,
                ToolImages.FOLDER + "/notes.txt")), filesIn(agent));
        assertEquals("a file at the top",
                Files.readString(workspace.resolve("screenshot-1700000000000-t" + first + ".png")));
    }

    @Test
    void theRunHistoryCapDeletesTheImagesOfTheOneRunItPrunesAndKeepsTheRestOfTheHistory() throws IOException {
        var agent = agent();
        var task = task(agent, Task.Status.ACTIVE);
        var runs = new ArrayList<Long>();
        IntStream.rangeClosed(0, TaskExecutor.MAX_RUNS_PER_TASK).forEach(i ->
                runs.add(run(task, TaskRun.Status.COMPLETED, i)));
        savedImage(agent, runs.getFirst());
        screenshot(agent, runs.getFirst());
        var ofTheOldestKept = savedImage(agent, runs.get(1));
        var ofTheNewest = savedImage(agent, runs.getLast());

        TaskExecutor.pruneRunHistory(task);

        assertEquals(0L, (long) Tx.run(() -> TaskRun.count("id = ?1", runs.getFirst())));
        assertEquals((long) TaskExecutor.MAX_RUNS_PER_TASK, (long) Tx.run(() -> TaskRun.count("task.id = ?1", task)));
        assertEquals(sorted(List.of(ofTheOldestKept, ofTheNewest)), filesIn(agent));
    }

    @Test
    void aTaskWithinTheCapKeepsTheImagesOfEveryRun() throws IOException {
        var agent = agent();
        var task = task(agent, Task.Status.ACTIVE);
        var images = new ArrayList<String>();
        IntStream.range(0, TaskExecutor.MAX_RUNS_PER_TASK).forEach(i ->
                images.add(savedImage(agent, run(task, TaskRun.Status.COMPLETED, i))));

        TaskExecutor.pruneRunHistory(task);

        assertEquals(sorted(images), filesIn(agent));
    }

    @Test
    void theCleanupJobDeletesTheImagesOfTheRunsOfEachTaskItExpiresAndKeepsAFreshTasks() throws IOException {
        var agent = agent();
        var expired = task(agent, Task.Status.COMPLETED);
        var fresh = task(agent, Task.Status.COMPLETED);
        savedImage(agent, run(expired, TaskRun.Status.COMPLETED, 0));
        screenshot(agent, run(expired, TaskRun.Status.FAILED, 1));
        var freshImage = savedImage(agent, run(fresh, TaskRun.Status.COMPLETED, 0));
        lastUpdatedDaysAgo(expired, TaskCleanupJob.DEFAULT_RETENTION_DAYS + 1);
        lastUpdatedDaysAgo(fresh, TaskCleanupJob.DEFAULT_RETENTION_DAYS - 1);

        new TaskCleanupJob().doJob();

        assertEquals(0L, (long) Tx.run(() -> Task.count("id = ?1", expired)));
        assertEquals(1L, (long) Tx.run(() -> Task.count("id = ?1", fresh)));
        assertEquals(List.of(freshImage), filesIn(agent));
    }

    @Test
    void resettingTheStatsDeletesTheImagesOfTheFinishedRunsAndKeepsARunningOnes() throws IOException {
        var agent = agent();
        var task = task(agent, Task.Status.ACTIVE);
        savedImage(agent, run(task, TaskRun.Status.COMPLETED, 0));
        savedImage(agent, run(task, TaskRun.Status.CANCELLED, 1));
        var running = savedImage(agent, run(task, TaskRun.Status.RUNNING, 2));

        assertIsOk(POST("/api/task-runs/reset", "application/json", "{}"));

        assertEquals(List.of(running), filesIn(agent));
    }

    @Test
    void theTaskToolsDeleteDeletesTheImagesOfTheRunsOfEveryTaskOfThatName() throws IOException {
        var agent = agent();
        var one = task(agent, Task.Status.COMPLETED, "report");
        var two = task(agent, Task.Status.COMPLETED, "report");
        var other = task(agent, Task.Status.COMPLETED, "digest");
        savedImage(agent, run(one, TaskRun.Status.COMPLETED, 0));
        screenshot(agent, run(two, TaskRun.Status.COMPLETED, 0));
        var otherImage = savedImage(agent, run(other, TaskRun.Status.COMPLETED, 0));

        var result = new TaskTool().execute("{\"action\": \"deleteTask\", \"name\": \"report\"}",
                Tx.run(() -> Agent.<Agent>findById(agent.id)));

        assertEquals("2 tasks named 'report' deleted.", result);
        assertEquals(List.of(otherImage), filesIn(agent));
    }

    @Test
    void aReminderThatDeletesItselfOnceDeliveredTakesTheImagesOfItsRunsAndKeepsAnotherTasks() throws IOException {
        var agent = agent();
        var reminder = task(agent, Task.Status.PENDING);
        Tx.run(() -> {
            Task row = Task.findById(reminder);
            row.payloadType = "reminder";
            row.autoDeleteOnComplete = true;
            row.delivery = "web";
            row.save();
        });
        savedImage(agent, run(reminder, TaskRun.Status.FAILED, 0));
        var othersImage = savedImage(agent, run(task(agent, Task.Status.COMPLETED), TaskRun.Status.COMPLETED, 0));
        var savedInTheFire = new ArrayList<String>();
        // A reminder's fire calls no tool, so the image of its own run is saved from the event that announces the run,
        // which its listeners hear on the fire's thread before the fire goes on.
        var unsubscribe = NotificationBus.subscribeEvents((type, data) -> {
            if (TaskLifecycleEvents.BUS_STARTED.equals(type) && reminder.equals(data.get("taskId"))) {
                savedInTheFire.add(savedImage(agent, (Long) data.get("runId")));
            }
        });

        try {
            TaskExecutor.runTask(Tx.run(() -> Task.<Task>findById(reminder)));
        } finally {
            unsubscribe.run();
        }

        assertEquals(1, savedInTheFire.size(), savedInTheFire.toString());
        assertEquals(0L, (long) Tx.run(() -> Task.count("id = ?1", reminder)));
        assertEquals(List.of(othersImage), filesIn(agent));
    }

    @Test
    void deletingASubagentDeletesTheImagesOfItsTasksRunsFromItsRootsWorkspace() throws IOException {
        var root = agent();
        var subagent = Tx.run(() -> AgentService.create("jf854-sub-" + suffix(), "openrouter", "gpt-4.1", null, null,
                false, Agent.findById(root.id)));
        agentNames.add(subagent.name);
        var subagentsRun = run(task(subagent, Task.Status.ACTIVE), TaskRun.Status.COMPLETED, 0);
        var rootsRun = run(task(root, Task.Status.ACTIVE), TaskRun.Status.COMPLETED, 0);
        savedImage(subagent, subagentsRun);
        screenshot(subagent, subagentsRun);
        var rootsImage = savedImage(root, rootsRun);
        assertEquals(3, filesIn(root).size(), "a subagent saves in its root agent's workspace");

        assertIsOk(DELETE("/api/agents/" + subagent.id));

        assertEquals(0L, (long) Tx.run(() -> TaskRun.count("id = ?1", subagentsRun)));
        assertEquals(List.of(rootsImage), filesIn(root));
    }

    @Test
    void deletingAnAgentTakesItsWorkspaceWithItsTaskRunsImagesAndKeepsAnotherAgents() throws IOException {
        var deleted = agent();
        var other = agent();
        savedImage(deleted, run(task(deleted, Task.Status.ACTIVE), TaskRun.Status.COMPLETED, 0));
        var othersImage = savedImage(other, run(task(other, Task.Status.ACTIVE), TaskRun.Status.COMPLETED, 0));

        assertIsOk(DELETE("/api/agents/" + deleted.id));

        assertFalse(Files.exists(AgentService.workspacePath(deleted.name)));
        assertEquals(List.of(othersImage), filesIn(other));
    }

    @Test
    void aDeleteThatRollsBackKeepsTheImages() throws IOException {
        var agent = agent();
        var task = task(agent, Task.Status.COMPLETED);
        var image = savedImage(agent, run(task, TaskRun.Status.COMPLETED, 0));

        var thrown = assertThrows(IllegalStateException.class, () -> Tx.run(() -> {
            TaskWriteService.deleteWithHistory(Task.findById(task));
            throw new IllegalStateException("rolled back");
        }));

        assertEquals("rolled back", thrown.getMessage());
        assertEquals(1L, (long) Tx.run(() -> Task.count("id = ?1", task)));
        assertEquals(List.of(image), filesIn(agent));
    }

    @Test
    void aLinkAtTheFolderKeepsTheDeleteOutOfWhereItLeadsAndIsLogged() throws IOException {
        var agent = agent();
        var task = task(agent, Task.Status.COMPLETED);
        var run = run(task, TaskRun.Status.COMPLETED, 0);
        var workspace = Files.createDirectories(AgentService.workspacePath(agent.name));
        var elsewhere = Files.createTempDirectory("jf854-");
        try {
            var outside = Files.writeString(elsewhere.resolve("shots-snap-1700000000000-1-t" + run + ".png"),
                    "outside");
            Files.createSymbolicLink(workspace.resolve(ToolImages.FOLDER), elsewhere);

            var events = EventLogger.captureForTest(() -> Tx.run(() -> {
                TaskWriteService.deleteWithHistory(Task.findById(task));
                return null;
            }));

            assertEquals(0L, (long) Tx.run(() -> Task.count("id = ?1", task)));
            assertEquals("outside", Files.readString(outside));
            assertEquals(List.of("The images of the deleted task runs were not deleted from " + agent.name
                    + "/tool-images: tool-images is a link, not a folder"), events.stream()
                    .filter(e -> "WARN".equals(e.level()) && e.message().startsWith("The images of the deleted"))
                    .map(EventLogger.Captured::message).toList());
        } finally {
            Files.deleteIfExists(workspace.resolve(ToolImages.FOLDER));
            deleteTree(elsewhere);
        }
    }

    @Test
    void anImageSavedForATaskRunAlreadyDeletedIsNotKeptWhileOneForARunStillThereIs() throws IOException {
        var agent = agent();
        var deletedTask = task(agent, Task.Status.ACTIVE);
        var gone = run(deletedTask, TaskRun.Status.RUNNING, 0);
        var live = run(task(agent, Task.Status.ACTIVE), TaskRun.Status.RUNNING, 0);
        assertIsOk(DELETE("/api/tasks/" + deletedTask));
        var png = ToolImagesTest.png(4, 3);

        var received = new AtomicReference<ToolImages.Received>();
        var events = EventLogger.captureForTest(() -> received.set(ToolContext.withScope(null, gone,
                () -> ToolImages.save(agent, "shots-snap", png, "image/png"))));
        var kept = savedImage(agent, live);

        assertEquals(new ToolImages.Received(
                List.of("[Tool image could not be read: it could not be saved in your workspace]"), List.of()),
                received.get());
        assertEquals(List.of(kept), filesIn(agent));
        var warnings = events.stream().filter(e -> "WARN".equals(e.level())).map(EventLogger.Captured::message)
                .toList();
        assertEquals(1, warnings.size(), warnings.toString());
        assertTrue(Pattern.matches(Pattern.quote("A tool image could not be saved as " + ToolImages.FOLDER
                + "/shots-snap-") + "\\d{13}-\\d+" + Pattern.quote("-t" + gone + ".png: its task run was deleted"),
                warnings.getFirst()), warnings.getFirst());
    }

    @Test
    void aScreenshotWrittenForATaskRunAlreadyDeletedIsRefusedAndNotKept() throws IOException {
        var agent = agent();
        var task = task(agent, Task.Status.ACTIVE);
        var gone = run(task, TaskRun.Status.RUNNING, 0);
        var file = ToolContext.withScope(null, gone, ToolImages::screenshotFile);
        assertIsOk(DELETE("/api/tasks/" + task));
        var png = ToolImagesTest.png(4, 3);

        var refused = assertThrows(IOException.class, () -> ToolImages.write(agent.name, file, png));

        assertEquals("its task run was deleted", refused.getMessage());
        var workspace = AgentService.workspacePath(agent.name);
        assertFalse(Files.exists(workspace.resolve(ToolImages.FOLDER)), "the refused write left the folder it made");
        assertTrue(Files.exists(workspace.resolve("AGENT.md")), "the agent is still there, and so is its workspace");
    }

    // --- helpers ---

    private Agent agent() {
        var agent = Tx.run(() -> AgentService.create("jf854-" + suffix(), "openrouter", "gpt-4.1"));
        agentNames.add(agent.name);
        return agent;
    }

    private static String suffix() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    private static Long task(Agent agent, Task.Status status) {
        return task(agent, status, "jf854-task-" + suffix());
    }

    private static Long task(Agent agent, Task.Status status, String name) {
        return Tx.run(() -> {
            var task = new Task();
            task.agent = Agent.findById(agent.id);
            task.name = name;
            task.type = Task.Type.IMMEDIATE;
            task.status = status;
            task.scheduledAt = AppClock.now();
            task.save();
            return task.id;
        });
    }

    /** A run of {@code taskId}, started {@code minute} minutes after the first, so the cap orders them. */
    private static Long run(Long taskId, TaskRun.Status status, int minute) {
        return Tx.run(() -> {
            var run = new TaskRun();
            run.task = Task.findById(taskId);
            run.startedAt = Instant.parse("2026-01-01T00:00:00Z").plus(minute, ChronoUnit.MINUTES);
            run.status = status;
            if (status != TaskRun.Status.RUNNING) run.completedAt = run.startedAt.plusSeconds(1);
            run.save();
            return run.id;
        });
    }

    /** {@code updatedAt} moved back by JPQL, since the entity's update hook stamps the time on every save. */
    private static void lastUpdatedDaysAgo(Long taskId, int days) {
        Tx.run(() -> JPA.em().createQuery("UPDATE Task t SET t.updatedAt = :past WHERE t.id = :id")
                .setParameter("past", AppClock.now().minus(days, ChronoUnit.DAYS))
                .setParameter("id", taskId)
                .executeUpdate());
    }

    /** An MCP image saved in a turn of task run {@code taskRunId}, or of no task run; its path in the workspace. */
    private static String savedImage(Agent agent, @Nullable Long taskRunId) {
        var png = ToolImagesTest.pngUnchecked(4, 3);
        var received = ToolContext.withScope(null, taskRunId,
                () -> ToolImages.save(agent, "shots-snap", png, "image/png"));
        assertEquals(1, received.images().size(), received.lines().toString());
        return received.images().getFirst().file();
    }

    /** A browser screenshot saved in a turn of task run {@code taskRunId}, as the screenshot tools save one. */
    private static String screenshot(Agent agent, Long taskRunId) throws IOException {
        var clock = Clock.fixed(Instant.ofEpochMilli(SHOT_TIME.getAndIncrement()), ZoneOffset.UTC);
        var file = AppClock.callWith(clock, () -> ToolContext.withScope(null, taskRunId, ToolImages::screenshotFile));
        ToolImages.write(agent.name, file, ToolImagesTest.png(4, 3));
        return file;
    }

    /** What is in the agent's tool-images folder, as paths in its workspace, sorted. */
    private static List<String> filesIn(Agent agent) throws IOException {
        var folder = AgentService.workspacePath(agent.name).resolve(ToolImages.FOLDER);
        if (!Files.isDirectory(folder)) return List.of();
        try (var files = Files.list(folder)) {
            return sorted(files.map(f -> ToolImages.FOLDER + "/" + f.getFileName()).toList());
        }
    }

    private static List<String> sorted(List<String> names) {
        return names.stream().sorted().toList();
    }

    private static void deleteTree(Path dir) throws IOException {
        if (!Files.exists(dir)) return;
        try (var paths = Files.walk(dir)) {
            for (var p : paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
        }
    }
}
