import agents.TaskRunSink;
import models.Agent;
import models.Task;
import models.TaskRun;
import models.TaskRunMessage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import play.db.jpa.JPA;
import play.test.UnitTest;
import services.TaskWriteService;
import services.Tx;
import utils.AppClock;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * JF-46: {@link TaskRunSink} closes a run only while it is RUNNING, so an operator's cancel stands whether it was saved
 * well before the fire ended or is being saved at the same moment.
 */
class TaskRunSinkTest extends UnitTest {

    private static final Instant STARTED = Instant.parse("2026-12-31T01:00:00Z");
    private static final Instant CANCELED_AT = STARTED.plusSeconds(20);
    private static final Instant ENDED_AT = STARTED.plusSeconds(90);

    /** The run's columns a close writes. */
    private record Row(TaskRun.Status status, Instant completedAt, Long durationMs, String outputSummary, String error) {}

    private static final Row CANCELED =
            new Row(TaskRun.Status.CANCELLED, CANCELED_AT, 20_000L, "Canceled by operator", null);

    private Long agentId;
    private Long taskId;
    private Long runId;
    private TaskRunSink sink;

    @BeforeEach
    void seedARunningRun() {
        var name = "jf46-sink-" + UUID.randomUUID().toString().substring(0, 8);
        sink = Tx.run(() -> {
            var agent = new Agent();
            agent.name = name;
            agent.modelProvider = "jf46-provider";
            agent.modelId = "jf46-model";
            agent.save();
            var task = new Task();
            task.agent = agent;
            task.name = name;
            task.description = "Report.";
            task.type = Task.Type.INTERVAL;
            task.status = Task.Status.RUNNING;
            task.save();
            var run = new TaskRun();
            run.task = task;
            run.startedAt = STARTED;
            run.status = TaskRun.Status.RUNNING;
            run.save();
            agentId = agent.id;
            taskId = task.id;
            runId = run.id;
            return new TaskRunSink(run);
        });
    }

    @AfterEach
    void deleteTheRun() {
        Tx.run(() -> {
            TaskRun.delete("task.id = ?1", taskId);
            Task.delete("id = ?1", taskId);
            Agent.delete("id = ?1", agentId);
        });
    }

    @Test
    void aCompletionClosesARunningRunWithItsReply() {
        atTheEnd(() -> sink.onComplete("The report."));

        assertEquals(new Row(TaskRun.Status.COMPLETED, ENDED_AT, 90_000L, "The report.", null), row());
    }

    @Test
    void aFailureClosesARunningRunWithItsError() {
        atTheEnd(() -> sink.onFailure("The disk is full"));

        assertEquals(new Row(TaskRun.Status.FAILED, ENDED_AT, 90_000L, null, "The disk is full"), row());
    }

    @Test
    void aCancelTheFireSeesClosesARunningRunWithItsNote() {
        atTheEnd(() -> sink.onCancelled("Canceled by operator", false));

        assertEquals(new Row(TaskRun.Status.CANCELLED, ENDED_AT, 90_000L, "Canceled by operator", null), row());
    }

    @Test
    void aCompletionAndThenAFailureLeaveACanceledRunAsTheCancelWroteIt() {
        Tx.run(this::cancelAsTheEndpointDoes);

        atTheEnd(() -> sink.onComplete("The report."));
        assertEquals(CANCELED, row(), "after the completion");
        atTheEnd(() -> sink.onFailure("The disk is full"));
        assertEquals(CANCELED, row(), "after the failure");
    }

    @Test
    void aCancelBeingSavedAsTheRunCompletesStands() throws Exception {
        closeWhileTheCancelIsBeingSaved(s -> s.onComplete("The report."));

        assertEquals(CANCELED, row());
    }

    @Test
    void aCancelBeingSavedAsTheRunFailsStands() throws Exception {
        closeWhileTheCancelIsBeingSaved(s -> s.onFailure("The disk is full"));

        assertEquals(CANCELED, row());
    }

    @Test
    void closingADeletedRunDoesNothing() {
        Tx.run(() -> TaskRun.delete("id = ?1", runId));

        atTheEnd(() -> sink.onComplete("The report."));
        atTheEnd(() -> sink.onFailure("The disk is full"));

        assertEquals(0L, (long) Tx.run(() -> TaskRun.count("id = ?1", runId)));
    }

    /** JF-1828: each threw a Hibernate assertion, which failed the fire. */
    @ParameterizedTest
    @ValueSource(strings = {"completion", "failure", "cancel"})
    void closingARunWhoseTaskIsBeingDeletedDoesNothing(String how) {
        RaceFixture.whileSaving(this::deleteTheTask, () -> {
            switch (how) {
                case "completion" -> sink.onComplete("The report.");
                case "failure" -> sink.onFailure("The disk is full");
                default -> sink.onCancelled("Canceled by operator", true);
            }
            return true;
        });

        assertNothingIsLeft();
    }

    /** H2 takes a row under one whose delete is not committed yet, and would keep the message with no run (JF-1828). */
    @Test
    void aMessageOfARunWhoseTaskIsBeingDeletedIsNotKept() {
        RaceFixture.whileSaving(this::deleteTheTask, () -> {
            sink.appendUserMessage("Report.", null);
            return true;
        });

        assertNothingIsLeft();
    }

    @Test
    void aMessageBeingSavedAsItsTaskIsDeletedGoesWithIt() {
        RaceFixture.whileSaving(() -> sink.appendUserMessage("Report.", null), () -> {
            Tx.run(this::deleteTheTask);
            return true;
        });

        assertNothingIsLeft();
    }

    private void deleteTheTask() {
        TaskWriteService.deleteWithHistory(Task.findById(taskId));
    }

    private void assertNothingIsLeft() {
        assertEquals(List.of(0L, 0L, 0L), Tx.run(() -> List.of(Task.count("id = ?1", taskId), TaskRun.count("id = ?1", runId),
                TaskRunMessage.count("taskRun.id = ?1", runId))));
    }

    /** The cancel has written the row and not yet committed when the sink closes the run, and commits as the sink waits. */
    private void closeWhileTheCancelIsBeingSaved(Consumer<TaskRunSink> close) throws Exception {
        var closing = new AtomicReference<CompletableFuture<Boolean>>();
        Tx.run(() -> {
            cancelAsTheEndpointDoes();
            JPA.em().flush();
            closing.set(RaceFixture.fork(() -> {
                atTheEnd(() -> close.accept(sink));
                return true;
            }));
            RaceFixture.awaitASessionWaitingOnThisTransaction();
        });
        assertTrue(closing.get().get(10, TimeUnit.SECONDS));
    }

    private void cancelAsTheEndpointDoes() {
        TaskRun run = TaskRun.findById(runId);
        run.completedAt = CANCELED_AT;
        run.durationMs = 20_000L;
        run.status = TaskRun.Status.CANCELLED;
        run.outputSummary = "Canceled by operator";
        run.save();
    }

    private static void atTheEnd(Runnable close) {
        AppClock.runWith(Clock.fixed(ENDED_AT, ZoneOffset.UTC), close);
    }

    private Row row() {
        return Tx.run(() -> {
            TaskRun run = TaskRun.findById(runId);
            return new Row(run.status, run.completedAt, run.durationMs, run.outputSummary, run.error);
        });
    }
}
