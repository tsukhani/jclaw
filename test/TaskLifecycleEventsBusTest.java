import com.google.gson.JsonElement;
import com.google.gson.JsonParser;
import models.Task;
import models.TaskRun;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import services.NotificationBus;
import services.TaskLifecycleEvents;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * JCLAW-22 (slice L): TaskLifecycleEvents publishes task.* events on the
 * NotificationBus (the SSE transport) in addition to writing the durable
 * event_log entry, so the Tasks UI updates in real time. The record* methods
 * read only entity fields, so the test works with in-memory entities; the bus
 * writes to a client on its own thread, so each test drains it before asserting.
 */
class TaskLifecycleEventsBusTest extends UnitTest {

    private final List<Runnable> unsubs = new ArrayList<>();

    @AfterEach
    void cleanup() {
        unsubs.forEach(Runnable::run);
        unsubs.clear();
    }

    /** Hears only {@code task.*} events for {@code taskId}: any turn in the JVM publishes too, an earlier class's still finishing included. */
    private void subscribe(long taskId, Consumer<String> listener) {
        unsubs.add(NotificationBus.subscribe(sse -> {
            var id = "\"taskId\":" + taskId;
            if (sse.contains("\"type\":\"task.") && (sse.contains(id + ",") || sse.contains(id + "}"))) listener.accept(sse);
        }));
    }

    private static Task task(long id, String name) {
        var t = new Task();
        t.id = id;
        t.name = name;
        t.type = Task.Type.CRON;
        return t;
    }

    private static TaskRun run(long id) {
        var r = new TaskRun();
        r.id = id;
        return r;
    }

    @Test
    void aFireAnnouncesItsLifecycleWithoutWaitingForAnEventClientWhoseWritesBlock() {
        var unblock = new CountDownLatch(1);
        var received = new CopyOnWriteArrayList<String>();
        subscribe(103L, sse -> {
            try {
                unblock.await();
                received.add(sse);
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            }
        });
        var task = task(103L, "t4");
        var run = run(203L);
        long fireMs;
        try {
            long start = System.nanoTime();
            TaskLifecycleEvents.recordStarted(task, run);
            TaskLifecycleEvents.recordCompleted(task, run, 1234L);
            TaskLifecycleEvents.recordDelivered(task, run, "telegram:1");
            fireMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            unblock.countDown();
            NotificationBus.awaitDetachedForTest();
        } finally {
            unblock.countDown();
        }

        assertTrue(fireMs < NotificationBus.LISTENER_TIMEOUT_MS / 2, "the fire waited " + fireMs + " ms on a blocked client");
        assertEquals(List.of(event("task.started"), event("task.completed"), event("task.delivered")),
                received.stream().map(sse -> JsonParser.parseString(sse.substring("data: ".length()))).toList());
    }

    private static JsonElement event(String type) {
        return JsonParser.parseString("{\"type\":\"" + type + "\",\"data\":{\"taskId\":103,\"runId\":203}}");
    }

    @Test
    void recordStartedPublishesTaskStartedWithIds() {
        var received = new CopyOnWriteArrayList<String>();
        subscribe(100L, received::add);

        TaskLifecycleEvents.recordStarted(task(100L, "t"), run(200L));
        NotificationBus.awaitDetachedForTest();

        assertEquals(1, received.size());
        var msg = received.getFirst();
        assertTrue(msg.contains("task.started"), msg);
        assertTrue(msg.contains("100"), msg);
        assertTrue(msg.contains("200"), msg);
    }

    @Test
    void recordCompletedPublishesTaskCompleted() {
        var received = new CopyOnWriteArrayList<String>();
        subscribe(101L, received::add);

        TaskLifecycleEvents.recordCompleted(task(101L, "t2"), run(201L), 1234L);
        NotificationBus.awaitDetachedForTest();

        assertEquals(1, received.size());
        assertTrue(received.getFirst().contains("task.completed"), received.getFirst());
        assertTrue(received.getFirst().contains("101"), received.getFirst());
    }

    @Test
    void recordLostPublishesTaskLostWithoutRunId() {
        var received = new CopyOnWriteArrayList<String>();
        subscribe(102L, received::add);

        TaskLifecycleEvents.recordLost(task(102L, "t3"), 90L);
        NotificationBus.awaitDetachedForTest();

        assertEquals(1, received.size());
        assertTrue(received.getFirst().contains("task.lost"), received.getFirst());
        assertTrue(received.getFirst().contains("102"), received.getFirst());
    }
}
