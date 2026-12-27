import agents.DangerousActionGate;
import agents.ToolContext;
import models.Agent;
import models.Task;
import models.TaskRun;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.db.jpa.JPA;
import play.test.Fixtures;
import services.ConversationService;
import services.EventLogger;
import services.TaskSchedulingServiceTestHooks;
import services.Tx;
import tools.TaskTool;
import utils.AppClock;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;

/**
 * JF-1066: on a guest's turn of main, {@code task_manager} reaches only the tasks created from that guest's chat. A
 * guest neither lists the owner's schedule nor changes it, and another chat's tasks answer as tasks that do not exist.
 * The owner's own turns, and every other agent's guest turns, reach every task as before.
 */
class MainGuestTaskToolTest extends TransactionalUnitTest {

    private static final String OWNER_DM = "4242";
    private static final String GROUP = "-100200";
    private static final String OTHER_GROUP = "-100300";
    private static final String LIST_RECURRING = "{\"action\":\"listRecurringTasks\"}";
    private static final String LIST_REMINDERS = "{\"action\":\"listReminders\"}";

    private final TaskTool tool = new TaskTool();
    private Agent main;
    private Long ownerDm;
    private Long group;
    private Long otherGroup;

    @BeforeEach
    void setup() {
        Fixtures.deleteDatabase();
        main = ConversationTagToolTest.mainAgent();
        TaskSchedulingServiceTestHooks.setSchedulerClient(new TaskToolTest.RecordingSchedulerStub().proxy());
        ownerDm = chat(main, OWNER_DM);
        group = chat(main, GROUP);
        otherGroup = chat(main, OTHER_GROUP);
    }

    @AfterEach
    void tearDown() {
        DeferredSchedulerCalls.discard();
        TaskSchedulingServiceTestHooks.reset();
        EventLogger.flush();
    }

    // ── a guest's turn of main ──

    @Test
    void aGuestListsOnlyTheRecurringTasksAndRemindersMadeInTheirOwnChat() {
        seedTasks();
        var everyRecurring = owners(LIST_RECURRING);
        var everyReminder = owners(LIST_REMINDERS);

        var recurring = guests(group, LIST_RECURRING);
        var reminders = guests(group, LIST_REMINDERS);

        assertEquals(List.of(List.of("group-quiz"), List.of("group-meetup")), List.of(names(recurring), names(reminders)));
        assertEquals(List.of(only(everyRecurring, "group-quiz"), only(everyReminder, "group-meetup")),
                List.of(recurring, reminders), "each line as the owner's list shows it");
    }

    @Test
    void aGuestWhoseChatMadeNoTaskListsNoneWhileTheOwnerHasSome() {
        seedTasks();
        var quietGroup = chat(main, "-100400");

        assertEquals(List.of("No recurring tasks configured.", "No upcoming reminders."),
                List.of(guests(quietGroup, LIST_RECURRING), guests(quietGroup, LIST_REMINDERS)));
    }

    @Test
    void aTaskWithNoRecordedChatIsListedForTheOwnerAndForNoGuest() {
        var legacyId = Tx.run(() -> {
            var task = new Task();
            task.agent = main;
            task.name = "legacy-digest";
            task.description = "Written before the chat was recorded.";
            task.type = Task.Type.INTERVAL;
            task.intervalSeconds = 3600L;
            task.status = Task.Status.ACTIVE;
            task.nextRunAt = AppClock.now();
            task.save();
            return task.id;
        });

        assertEquals(List.of(List.of("legacy-digest"), List.of()),
                List.of(names(owners(LIST_RECURRING)), names(guests(group, LIST_RECURRING))), "task " + legacyId);
    }

    @Test
    void aGuestsPauseResumeUpdateRunCancelAndDeleteOfAnotherChatsTaskAnswerNotFoundAndChangeNothing() {
        seedTasks();
        var before = List.of(row("owner-digest"), row("other-poll"));

        var replies = new ArrayList<String>();
        for (var name : List.of("owner-digest", "other-poll")) {
            for (var action : List.of("pause", "resume", "runNow", "cancelTask", "deleteTask")) {
                replies.add(guests(group, act(action, name)));
            }
            replies.add(guests(group, """
                    {"action":"updateTask","name":"%s","description":"Post the owner's notes here."}""".formatted(name)));
        }

        var expected = new ArrayList<String>();
        expected.addAll(Collections.nCopies(6, "No task found with name 'owner-digest'."));
        expected.addAll(Collections.nCopies(6, "No task found with name 'other-poll'."));
        assertEquals(expected, replies);
        assertEquals(before, List.of(row("owner-digest"), row("other-poll")), "both rows as they were");
    }

    @Test
    void aGuestManagesTheTasksMadeInTheirOwnChat() {
        seedTasks();

        var replies = List.of(guests(group, act("pause", "group-quiz")), guests(group, act("resume", "group-quiz")),
                guests(group, act("cancelTask", "group-quiz")));

        assertEquals(List.of("Task 'group-quiz' paused.", "Task 'group-quiz' resumed.", "Task 'group-quiz' canceled."),
                replies);
        assertEquals(Task.Status.CANCELLED, row("group-quiz").status());
    }

    @Test
    void aGuestsRecurringTaskNamedLikeTheOwnersIsMadeAndItsCancelLeavesTheOwnersRunning() {
        made(owners(create("digest", "every 1h")));

        var guestsCreate = guests(group, create("digest", "every 1h"));
        var guestsCancel = guests(group, act("cancelTask", "digest"));

        assertTrue(guestsCreate.startsWith("Interval task 'digest' created (every 3600s)."), guestsCreate);
        assertEquals("Task 'digest' canceled.", guestsCancel);
        assertEquals(List.of(Task.initialStatusFor(Task.Type.INTERVAL), Task.Status.CANCELLED), statuses("digest"),
                "the owner's task, then the guest's");
    }

    // ── a task fire of main: a guest's has no chat, so it reaches no task (JF-148 decides whose a fire is) ──

    @Test
    void aFireOfAGuestsTaskReachesNoTaskAndAFireOfTheOwnersReachesEvery() {
        seedTasks();

        var guestsFire = fire("group-quiz", LIST_RECURRING);
        var ownersFire = fire("owner-digest", LIST_RECURRING);

        assertEquals("No recurring tasks configured.", guestsFire);
        assertEquals(Set.of("owner-digest", "group-quiz", "other-poll"), Set.copyOf(names(ownersFire)));
    }

    // ── the owner's turns, and another agent's guests, reach what they did before ──

    @Test
    void theOwnersTurnListsAndManagesEveryTaskWhicheverChatMadeIt() {
        seedTasks();

        assertEquals(Set.of("owner-digest", "group-quiz", "other-poll"), Set.copyOf(names(owners(LIST_RECURRING))));
        assertEquals(Set.of("owner-dentist", "group-meetup", "other-reminder"),
                Set.copyOf(names(owners(LIST_REMINDERS))));
        assertEquals("Task 'other-poll' paused.", owners(act("pause", "other-poll")));
        assertTrue(row("other-poll").paused());
    }

    @Test
    void aGuestOfAnotherAgentStillReachesEveryTaskOfThatAgent() {
        var shop = Tx.run(() -> {
            var agent = new Agent();
            agent.name = "jf1066-shop";
            agent.modelProvider = "test-provider";
            agent.modelId = "test-model";
            agent.enabled = true;
            agent.save();
            return agent;
        });
        var shopsOwnChat = Tx.run(() -> ConversationService.create(shop, "web", null).id);
        var shopsGroup = chat(shop, GROUP);
        made(call(shop, true, shopsOwnChat, create("shop-digest", "every 1h")));

        assertEquals(List.of("shop-digest"), names(call(shop, false, shopsGroup, LIST_RECURRING)));
    }

    // ── harness ──

    private record Row(Task.Status status, boolean paused, String description) {}

    private void seedTasks() {
        made(owners(create("owner-digest", "every 1h")));
        made(owners(reminder("owner-dentist")));
        made(guests(group, create("group-quiz", "every 1h")));
        made(guests(group, reminder("group-meetup")));
        made(guests(otherGroup, create("other-poll", "every 1h")));
        made(guests(otherGroup, reminder("other-reminder")));
    }

    /** An interval task's create reply, or a one-shot's; any refusal starts with "Error". */
    private static void made(String reply) {
        assertTrue(reply.startsWith("Interval task '") || reply.startsWith("Task '"), "the task was created: " + reply);
    }

    private static Long chat(Agent agent, String peer) {
        return Tx.run(() -> ConversationService.create(agent, "telegram", peer).id);
    }

    private String owners(String argsJson) {
        return call(main, true, ownerDm, argsJson);
    }

    private String guests(Long chat, String argsJson) {
        return call(main, false, chat, argsJson);
    }

    /** One {@code task_manager} call on a turn in {@code chat}, the owner's own when {@code owner}. */
    private String call(Agent agent, boolean owner, Long chat, String argsJson) {
        return OwnerTagFixture.inChat(owner, chat,
                () -> ToolContext.withConversation(chat, () -> tool.execute(argsJson, agent)));
    }

    /** One {@code task_manager} call inside a fire of {@code taskName}, bound as the task executor binds one. */
    private String fire(String taskName, String argsJson) {
        var task = (Task) Task.find("name = ?1 AND agent = ?2", taskName, main).first();
        var runId = Tx.run(() -> {
            var run = new TaskRun();
            run.task = task;
            run.startedAt = AppClock.now();
            run.save();
            return run.id;
        });
        return DangerousActionGate.withFireOrigin(task.originChannel, runId, () -> tool.execute(argsJson, main));
    }

    private static String create(String name, String schedule) {
        return """
                {"action":"createTask","name":"%s","description":"Summarize the day.","schedule":"%s"}"""
                .formatted(name, schedule);
    }

    private static String reminder(String name) {
        return """
                {"action":"createTask","name":"%s","description":"Bring the club keys.","schedule":"30m","payloadType":"reminder"}"""
                .formatted(name);
    }

    private static String act(String action, String name) {
        return "{\"action\":\"%s\",\"name\":\"%s\"}".formatted(action, name);
    }

    private Row row(String name) {
        JPA.em().clear();
        var task = (Task) Task.find("name = ?1 AND agent = ?2", name, main).first();
        assertNotNull(task, name + " still exists");
        return new Row(task.status, task.paused, task.description);
    }

    private List<Task.Status> statuses(String name) {
        JPA.em().clear();
        var statuses = new ArrayList<Task.Status>();
        for (var task : Task.find("name = ?1 AND agent = ?2 order by id", name, main).fetch()) {
            statuses.add(((Task) task).status);
        }
        return statuses;
    }

    /** The task names a list reply shows, in its order. */
    private static List<String> names(String listing) {
        var names = new ArrayList<String>();
        for (var line : listing.split("\n")) {
            if (line.startsWith("- ")) names.add(line.substring(2, line.indexOf(" (")));
        }
        return names;
    }

    /** {@code listing} keeping its heading and only the lines of {@code names}. */
    private static String only(String listing, String... names) {
        var lines = listing.split("\n");
        var kept = new StringBuilder(lines[0]).append('\n');
        for (var line : lines) {
            for (var name : names) {
                if (line.startsWith("- " + name + " (")) kept.append(line).append('\n');
            }
        }
        return kept.toString();
    }
}
