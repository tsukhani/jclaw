import agents.TaskRunSink;
import com.google.gson.JsonParser;
import models.Agent;
import models.Conversation;
import models.ScrapeJob;
import models.SubagentRun;
import models.Task;
import models.TaskRun;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import services.AgentService;
import services.BackgroundWork;
import services.BackgroundWork.Item;
import services.BackgroundWork.Kind;
import services.BackgroundWork.Status;
import services.ConversationService;
import services.NotificationBus;
import services.SubagentRegistry;
import services.TaskExecutor;
import services.TaskFireDeadline;
import services.Tx;
import services.scrape.ScrapeJobService;
import services.scrape.ScrapeReason;
import services.scrape.ScrapeRung;
import tools.WebScrapeTool;
import tools.scrape.CrawlListener;
import tools.scrape.ScrapeJobRequest;
import utils.AppClock;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

/**
 * A conversation's background work (JF-207): which subagent runs, coding runs, scrape jobs and task runs it lists,
 * the status, elapsed time and outcome each carries, how long an ended item stays, and the announcement each change
 * makes. Listings are read at a fixed instant, so elapsed times are exact.
 *
 * <p>No {@code Fixtures.deleteDatabase()}: every row here belongs to an agent this class creates and every listing is
 * of a conversation it creates. Live scrape jobs run through {@link ScrapeJobService#submitForTest} with a crawler that
 * fetches nothing; the rows seeded directly are running, paused, interrupted or finished, which no dispatch in this
 * class starts.
 */
class BackgroundWorkTest extends UnitTest {

    private static final Instant NOW = Instant.parse("2026-12-05T10:00:00Z");
    private static final Duration WAIT = Duration.ofSeconds(20);
    /** The owner the operator's and main's listings pass: every agent's items. */
    private static final Long EVERYONE = null;

    private final List<Agent> agents = new ArrayList<>();
    private final List<CountDownLatch> releases = new ArrayList<>();
    private final List<Semaphore> gates = new ArrayList<>();
    /** Jobs a crawl thread runs, which must end before their agent is deleted. */
    private final List<Long> liveJobs = new ArrayList<>();

    @AfterEach
    void cleanUp() {
        releases.forEach(CountDownLatch::countDown);
        gates.forEach(gate -> gate.release(Integer.MAX_VALUE / 2));
        for (var id : liveJobs) {
            awaitEnded(id);
        }
        for (var agent : agents) {
            Tx.run(() -> {
                Agent row = Agent.findById(agent.id);
                if (row != null) AgentService.delete(row);
                return null;
            });
        }
    }

    // ==================== the vocabulary ====================

    @Test
    void eachKindsOwnStatusReadsAsOneVocabulary() {
        var subagent = Arrays.stream(SubagentRun.Status.values())
                .collect(Collectors.toUnmodifiableMap(Function.identity(), BackgroundWork::statusOf));
        assertEquals(Map.of(SubagentRun.Status.RUNNING, Status.RUNNING, SubagentRun.Status.COMPLETED, Status.COMPLETED,
                SubagentRun.Status.FAILED, Status.FAILED, SubagentRun.Status.KILLED, Status.STOPPED,
                SubagentRun.Status.TIMEOUT, Status.TIMED_OUT), subagent);

        var scrape = Arrays.stream(ScrapeJob.State.values())
                .collect(Collectors.toUnmodifiableMap(Function.identity(), BackgroundWork::statusOf));
        assertEquals(Map.of(ScrapeJob.State.PENDING, Status.WAITING, ScrapeJob.State.RUNNING, Status.RUNNING,
                ScrapeJob.State.PAUSED, Status.PAUSED, ScrapeJob.State.INTERRUPTED, Status.PAUSED,
                ScrapeJob.State.SUCCEEDED, Status.COMPLETED, ScrapeJob.State.FAILED, Status.FAILED,
                ScrapeJob.State.CANCELLED, Status.STOPPED), scrape);

        var task = Arrays.stream(TaskRun.Status.values()).collect(Collectors.toUnmodifiableMap(Function.identity(),
                s -> BackgroundWork.statusOf(taskRunOf(s, "Canceled by operator"))));
        assertEquals(Map.of(TaskRun.Status.RUNNING, Status.RUNNING, TaskRun.Status.COMPLETED, Status.COMPLETED,
                TaskRun.Status.FAILED, Status.FAILED, TaskRun.Status.CANCELLED, Status.STOPPED), task);

        // A task run records a cut by its fire's deadline only as canceled, with the deadline's note as its summary.
        var canceled = Stream.of(TaskFireDeadline.ceilingNote(Duration.ofMinutes(30)),
                        TaskFireDeadline.idleNote(Duration.ofSeconds(1)), "Canceled by operator",
                        "Canceled: exceeded max run duration of 30 minutes", "")
                .collect(Collectors.toMap(Function.identity(),
                        note -> BackgroundWork.statusOf(taskRunOf(TaskRun.Status.CANCELLED, note)), (_, last) -> last,
                        LinkedHashMap::new));
        canceled.put("null", BackgroundWork.statusOf(taskRunOf(TaskRun.Status.CANCELLED, null)));
        var expected = new LinkedHashMap<String, Status>();
        expected.put("Canceled: exceeded max run duration of 1800 seconds", Status.TIMED_OUT);
        expected.put("Canceled: no activity for 1 seconds", Status.TIMED_OUT);
        expected.put("Canceled by operator", Status.STOPPED);
        expected.put("Canceled: exceeded max run duration of 30 minutes", Status.STOPPED);
        expected.put("", Status.STOPPED);
        expected.put("null", Status.STOPPED);
        assertEquals(expected, canceled);
        assertEquals(Status.COMPLETED, BackgroundWork.statusOf(taskRunOf(TaskRun.Status.COMPLETED,
                TaskFireDeadline.idleNote(Duration.ofSeconds(5)))), "a completed run's output may read like a note");

        var ended = Arrays.stream(Status.values())
                .collect(Collectors.toUnmodifiableMap(Function.identity(), Status::ended));
        assertEquals(Map.of(Status.WAITING, false, Status.RUNNING, false, Status.PAUSED, false,
                Status.COMPLETED, true, Status.FAILED, true, Status.STOPPED, true, Status.TIMED_OUT, true), ended);
    }

    // ==================== what is listed ====================

    @Test
    void aChatsRunningWorkIsListedOldestFirstWithItsStatusAndElapsedTime() {
        var agent = agent("bw-list");
        var helper = agent("bw-helper");
        var coder = agent("bw-coder");
        var chat = chat(agent, "web", null);
        var helperChat = chat(helper, "subagent", null);
        var coderChat = chat(coder, "subagent", null);

        var subagent = subagentRun(agent, helper, chat, helperChat, r -> {
            r.label = "research";
            r.startedAt = NOW.minusSeconds(120);
        });
        var coding = subagentRun(agent, coder, chat, coderChat, r -> {
            r.runtime = "acp";
            r.startedAt = NOW.minusSeconds(60);
        });
        // No process runs this row, as after a restart until reconcile queues it again, so it shows the time it recorded.
        var crawling = scrapeJob(agent, chat, "https://crawling.test/", j -> {
            j.state = ScrapeJob.State.RUNNING;
            j.createdAt = NOW.minusSeconds(90);
            j.startedAt = NOW.minusSeconds(30);
            j.runtimeMillis = 45_000;
        });
        var paused = scrapeJob(agent, chat, "https://paused.test/", j -> {
            j.state = ScrapeJob.State.PAUSED;
            j.createdAt = NOW.minusSeconds(300);
            j.startedAt = NOW.minusSeconds(200);
            j.runtimeMillis = 12_000;
            j.stopReason = "paused";
        });
        var task = task(agent, "nightly-digest", null, null);
        var taskRun = taskRun(task, r -> {
            r.ranFromConversationId = chat;
            r.startedAt = NOW.minusSeconds(10);
        });

        var listing = listing(chat, EVERYONE);

        assertEquals(NOW.toString(), listing.asOf());
        assertEquals(List.of(
                new Item(Kind.SCRAPE, paused, "https://paused.test/", agent.name, Status.PAUSED, "PAUSED",
                        NOW.minusSeconds(300).toString(), null, 12_000, null, false, false, false, null, null, null, null),
                new Item(Kind.SUBAGENT, subagent, "research", helper.name, Status.RUNNING, "RUNNING",
                        NOW.minusSeconds(120).toString(), null, 120_000, null, false, false, false, null, helperChat, helper.id, null),
                new Item(Kind.SCRAPE, crawling, "https://crawling.test/", agent.name, Status.RUNNING, "RUNNING",
                        NOW.minusSeconds(90).toString(), null, 45_000, null, false, false, false, null, null, null, null),
                new Item(Kind.CODING, coding, coder.name, coder.name, Status.RUNNING, "RUNNING",
                        NOW.minusSeconds(60).toString(), null, 60_000, null, false, false, false, null, coderChat, coder.id, null),
                new Item(Kind.TASK, taskRun, "nightly-digest", agent.name, Status.RUNNING, "RUNNING",
                        NOW.minusSeconds(10).toString(), null, 10_000, null, false, false, false, null, null, null, task)),
                listing.running());
        assertEquals(List.of(), listing.ended());
    }

    @Test
    void onlyARunningCodingRunSaysWhetherItThinksAndHowLongItHasSentNothing() {
        var agent = agent("bw-thinks");
        var chat = chat(agent, "web", null);
        var coding = subagentRun(agent, agent, chat, chat(agent, "subagent", null), r -> r.runtime = "acp");
        var helper = subagentRun(agent, agent, chat, chat(agent, "subagent", null), r -> r.runtime = null);
        for (var run : List.of(coding, helper)) SubagentRegistry.register(run, new CompletableFuture<>());
        try {
            SubagentRegistry.noteThinking(coding, true);
            var rows = listing(chat, EVERYONE).running().stream().collect(Collectors.toUnmodifiableMap(Item::id, r -> r));
            assertTrue(rows.get(coding).thinking());
            assertTrue(rows.get(coding).quietMs() >= 0 && rows.get(coding).quietMs() < 60_000, rows.get(coding).toString());
            assertFalse(rows.get(helper).thinking());
            assertNull(rows.get(helper).quietMs(), "only a coding run reports its steps to the panel");

            SubagentRegistry.noteThinking(coding, false);
            assertFalse(listing(chat, EVERYONE).running().stream().anyMatch(Item::thinking));
        } finally {
            for (var run : List.of(coding, helper)) SubagentRegistry.unregister(run);
        }
    }

    @Test
    void aRunWrittenBeforeTheRuntimeColumnIsACodingRunWhenItHasAWorkdir() {
        var agent = agent("bw-legacy");
        var coder = agent("bw-legacy-coder");
        var helper = agent("bw-legacy-helper");
        var chat = chat(agent, "web", null);
        var coderChat = chat(coder, "subagent", null);
        var helperChat = chat(helper, "subagent", null);
        var legacyCoding = subagentRun(agent, coder, chat, coderChat, r -> {
            r.runtime = null;
            r.workdir = "/Users/admin/coding/jclaw-ops";
            r.startedAt = NOW.minusSeconds(60);
        });
        var nativeRun = subagentRun(agent, helper, chat, helperChat, r -> {
            r.runtime = null;
            r.workdir = null;
            r.startedAt = NOW.minusSeconds(30);
        });

        var listing = listing(chat, EVERYONE);

        assertEquals(List.of(
                new Item(Kind.CODING, legacyCoding, coder.name, coder.name, Status.RUNNING, "RUNNING",
                        NOW.minusSeconds(60).toString(), null, 60_000, null, false, false, false, null, coderChat, coder.id, null),
                new Item(Kind.SUBAGENT, nativeRun, helper.name, helper.name, Status.RUNNING, "RUNNING",
                        NOW.minusSeconds(30).toString(), null, 30_000, null, false, false, false, null, helperChat, helper.id, null)),
                listing.running());
    }

    @Test
    void aChatWithNoBackgroundWorkListsNothing() {
        var agent = agent("bw-empty");
        var chat = chat(agent, "web", null);

        var listing = listing(chat, EVERYONE);

        assertEquals(new BackgroundWork.Listing(NOW.toString(), List.of(), List.of()), listing);
    }

    @Test
    void onlyTheWorkOfThisChatIsListed() {
        var agent = agent("bw-scope");
        var helper = agent("bw-scope-helper");
        var chat = chat(agent, "web", null);
        var otherChat = chat(agent, "web", null);
        var helperChat = chat(helper, "subagent", null);
        var mine = subagentRun(agent, helper, chat, helperChat, r -> r.startedAt = NOW.minusSeconds(5));
        subagentRun(agent, helper, otherChat, helperChat, r -> r.startedAt = NOW.minusSeconds(5));
        scrapeJob(agent, otherChat, "https://elsewhere.test/", j -> {
            j.state = ScrapeJob.State.RUNNING;
            j.startedAt = NOW.minusSeconds(5);
        });
        var task = task(agent, "elsewhere", "web:" + otherChat, null);
        taskRun(task, r -> r.ranFromConversationId = otherChat);
        // A run a task fire started belongs to that fire, not to any chat.
        var fire = taskRun(task(agent, "fire", null, null), _ -> {});
        Tx.run(() -> {
            var run = newRun(agent, helper, null, helperChat);
            run.parentTaskRun = TaskRun.findById(fire);
            run.save();
            return null;
        });

        assertEquals(List.of(mine), ids(listing(chat, EVERYONE).running()));
    }

    @Test
    void aTaskRunIsListedInTheChatThatRanItAndInTheChatsItDeliversTo() {
        var agent = agent("bw-task");
        var other = agent("bw-task-other");
        var ranFrom = chat(agent, "web", null);
        var webTarget = chat(agent, "web", null);
        var telegram = chat(agent, "telegram", "777");
        var otherTelegram = chat(other, "telegram", "777");

        var asked = taskRun(task(agent, "asked", null, null), r -> r.ranFromConversationId = ranFrom);
        var toWeb = taskRun(task(agent, "to-web", "web:" + webTarget, null), _ -> {});
        var toTelegram = taskRun(task(agent, "to-telegram", "telegram:777", null), _ -> {});
        // The same peer id under another agent's binding is another chat.
        var othersTelegram = taskRun(task(other, "others-telegram", "telegram:777", null), _ -> {});
        // A reminder's fire is a nudge, listed on the Reminders page rather than as work.
        taskRun(task(agent, "reminder", "web:" + webTarget, "reminder"), r -> r.ranFromConversationId = ranFrom);

        assertEquals(List.of(asked), ids(listing(ranFrom, EVERYONE).running()));
        assertEquals(List.of(toWeb), ids(listing(webTarget, EVERYONE).running()));
        assertEquals(List.of(toTelegram), ids(listing(telegram, EVERYONE).running()));
        assertEquals(List.of(othersTelegram), ids(listing(otherTelegram, EVERYONE).running()));
    }

    @Test
    void aTaskRunWhoseDeliveryCapitalizesItsChannelIsListedAndAnnouncedInTheChatItIsSentTo() {
        // The dispatcher lowercases a delivery's channel and sends to its target as written, so these reach the chats.
        var agent = agent("bw-task-case");
        var web = chat(agent, "web", null);
        var telegram = chat(agent, "telegram", "777");
        var longerPeer = chat(agent, "telegram", "7770");
        var heard = listen(Set.of(web, telegram, longerPeer));
        try {
            var toWeb = taskRun(task(agent, "to-web", "WEB:" + web, null), _ -> {});
            var toTelegram = taskRun(task(agent, "to-telegram", "Telegram:777", null), _ -> {});
            var toLongerPeer = taskRun(task(agent, "to-longer-peer", "TELEGRAM:7770", null), _ -> {});

            BackgroundWork.announceTaskRun(toWeb);
            BackgroundWork.announceTaskRun(toTelegram);
            BackgroundWork.announceTaskRun(toLongerPeer);

            assertEquals(List.of(toWeb), ids(listing(web, EVERYONE).running()));
            assertEquals(List.of(toTelegram), ids(listing(telegram, EVERYONE).running()));
            assertEquals(List.of(toLongerPeer), ids(listing(longerPeer, EVERYONE).running()));
            assertEquals(List.of(web + " TASK " + toWeb + " RUNNING", telegram + " TASK " + toTelegram + " RUNNING",
                    longerPeer + " TASK " + toLongerPeer + " RUNNING"), heard.events());
        } finally {
            heard.stop();
        }
    }

    // JF-1221: an agent_spawn callee's chat takes its caller's channel and peer, the key of the callee's own chat there.
    @Test
    void aTaskRunDeliveringToAPeerIsWorkOfItsAgentsOwnChatThereAndNotOfItsHandOffChat() {
        var caller = agent("bw-hand-off-caller");
        var callee = agent("bw-hand-off-callee");
        var own = chat(callee, "telegram", "-100881");
        var callerChat = chat(caller, "telegram", "-100881");
        var handOff = Tx.run(() -> {
            var child = ConversationService.create(Agent.findById(callee.id), "telegram", "-100881");
            child.parentConversation = Conversation.findById(callerChat);
            child.save();
            return child.id;
        });
        subagentRun(caller, callee, callerChat, handOff, _ -> {});
        var run = taskRun(task(callee, "to-group", "telegram:-100881", null), _ -> {});

        assertEquals(Map.of(own, 1), going(List.of(own, handOff), EVERYONE));
        assertEquals(List.of(List.of(run), List.of()),
                List.of(ids(listing(own, EVERYONE).running()), ids(listing(handOff, EVERYONE).running())),
                "[B's own chat, B's hand-off chat]");
    }

    @Test
    void aPausedScrapeGivesNoReasonAndOneRestartsInterruptedSaysWhereToResumeIt() {
        var agent = agent("bw-scrape-paused");
        var chat = chat(agent, "web", null);
        // RUNNING with no crawl in this process, so pause() pauses it at once, writing what an operator's pause writes.
        var paused = scrapeJob(agent, chat, "https://paused.test/", j -> {
            j.state = ScrapeJob.State.RUNNING;
            j.startedAt = NOW.minusSeconds(5);
        });
        assertEquals(ScrapeJobService.PauseResult.PAUSED, ScrapeJobService.pause(paused));
        // As ScrapeJobService.reconcile leaves a job it found running MAX_INTERRUPTIONS times.
        var interrupted = scrapeJob(agent, chat, "https://interrupted.test/", j -> {
            j.state = ScrapeJob.State.INTERRUPTED;
            j.interruptions = ScrapeJobService.MAX_INTERRUPTIONS;
            j.stopReason = "interrupted 3 times while running; resume it to continue";
        });

        var outcomes = new LinkedHashMap<Long, String>();
        listing(chat, EVERYONE).running().forEach(item -> outcomes.put(item.id(), item.outcome()));

        var expected = new LinkedHashMap<Long, String>();
        expected.put(paused, null);
        expected.put(interrupted, "Stopped by 3 restarts while it ran; resume it on the Scrapes page");
        assertEquals(expected, outcomes);
    }

    @Test
    void anAgentsListingHoldsOnlyItsOwnItemsOfEachKindRunningAndEnded() {
        var agent = agent("bw-reach");
        var operatorsAgent = agent("bw-reach-main");
        var helper = agent("bw-reach-helper");
        var chat = chat(agent, "web", null);
        var helperChat = chat(helper, "subagent", null);
        var ownRun = subagentRun(agent, helper, chat, helperChat, r -> r.startedAt = NOW.minusSeconds(60));
        var foreignRun = subagentRun(operatorsAgent, helper, chat, helperChat, r -> r.startedAt = NOW.minusSeconds(50));
        var ownJob = scrapeJob(agent, chat, "https://own.test/", j -> {
            j.state = ScrapeJob.State.RUNNING;
            j.createdAt = NOW.minusSeconds(40);
        });
        var foreignJob = scrapeJob(operatorsAgent, chat, "https://foreign.test/", j -> {
            j.state = ScrapeJob.State.RUNNING;
            j.createdAt = NOW.minusSeconds(30);
        });
        var ownTask = taskRun(task(agent, "own-task", null, null), r -> {
            r.ranFromConversationId = chat;
            r.startedAt = NOW.minusSeconds(20);
        });
        // The operator pointed another agent's task at this chat.
        var foreignTask = taskRun(task(operatorsAgent, "operators-task", "web:" + chat, null),
                r -> r.startedAt = NOW.minusSeconds(10));
        var ownEndedRun = subagentRun(agent, helper, chat, helperChat, r -> ended(r, SubagentRun.Status.COMPLETED, 6, "ok"));
        var foreignEndedRun = subagentRun(operatorsAgent, helper, chat, helperChat,
                r -> ended(r, SubagentRun.Status.COMPLETED, 5, "ok"));
        var ownEndedJob = scrapeJob(agent, chat, "https://own-ended.test/",
                j -> ended(j, ScrapeJob.State.SUCCEEDED, 4, null, null));
        var foreignEndedJob = scrapeJob(operatorsAgent, chat, "https://foreign-ended.test/",
                j -> ended(j, ScrapeJob.State.SUCCEEDED, 3, null, null));
        var ownEndedTask = taskRun(task(agent, "own-ended", null, null),
                r -> ended(r, chat, TaskRun.Status.COMPLETED, 2, null, "done"));
        var foreignEndedTask = taskRun(task(operatorsAgent, "operators-ended", "web:" + chat, null),
                r -> ended(r, null, TaskRun.Status.COMPLETED, 1, null, "done"));

        var asAgent = listing(chat, agent.id);
        assertEquals(List.of(Kind.SUBAGENT + "#" + ownRun, Kind.SCRAPE + "#" + ownJob, Kind.TASK + "#" + ownTask),
                keys(asAgent.running()));
        assertEquals(List.of(Kind.TASK + "#" + ownEndedTask, Kind.SCRAPE + "#" + ownEndedJob,
                Kind.SUBAGENT + "#" + ownEndedRun), keys(asAgent.ended()));

        var asOperator = listing(chat, EVERYONE);
        assertEquals(List.of(Kind.SUBAGENT + "#" + ownRun, Kind.SUBAGENT + "#" + foreignRun, Kind.SCRAPE + "#" + ownJob,
                Kind.SCRAPE + "#" + foreignJob, Kind.TASK + "#" + ownTask, Kind.TASK + "#" + foreignTask),
                keys(asOperator.running()));
        assertEquals(List.of(Kind.TASK + "#" + foreignEndedTask, Kind.TASK + "#" + ownEndedTask,
                Kind.SCRAPE + "#" + foreignEndedJob, Kind.SCRAPE + "#" + ownEndedJob,
                Kind.SUBAGENT + "#" + foreignEndedRun, Kind.SUBAGENT + "#" + ownEndedRun), keys(asOperator.ended()));
    }

    @Test
    void anAgentsOwnItemIsListedWhenTheCapIsFullOfItemsItCannotReach() {
        var agent = agent("bw-reach-cap");
        var operatorsAgent = agent("bw-reach-cap-main");
        var chat = chat(agent, "web", null);
        var operatorsTask = task(operatorsAgent, "operators-task", "web:" + chat, null);
        // Every foreign run started before the agent's own, so a cap counted before the pin keeps only them.
        var foreign = Tx.run(() -> {
            var ids = new ArrayList<Long>();
            IntStream.range(0, BackgroundWork.MAX_PER_KIND).forEach(i -> {
                var run = new TaskRun();
                run.task = Task.findById(operatorsTask);
                run.status = TaskRun.Status.RUNNING;
                run.startedAt = NOW.minusSeconds(600L - i);
                run.save();
                ids.add(run.id);
            });
            return ids;
        });
        var own = taskRun(task(agent, "own-task", null, null), r -> {
            r.ranFromConversationId = chat;
            r.startedAt = NOW.minusSeconds(10);
        });

        assertEquals(List.of(own), ids(listing(chat, agent.id).running()));
        assertEquals(foreign, ids(listing(chat, EVERYONE).running()), "the cap keeps each kind's oldest running items");
    }

    // ==================== what is going, in every conversation ====================

    @Test
    void goingCountsEachConversationsRunningAndWaitingWorkAsItsOwnListingShowsIt() {
        var agent = agent("bw-going");
        var helper = agent("bw-going-helper");
        var runs = chat(agent, "web", null);
        var scrapes = chat(agent, "web", null);
        var stalled = chat(agent, "web", null);
        var ranFrom = chat(agent, "web", null);
        var webTarget = chat(agent, "web", null);
        var telegram = chat(agent, "telegram", "778");
        var quiet = chat(agent, "web", null);
        var mine = List.of(runs, scrapes, stalled, ranFrom, webTarget, telegram, quiet);

        subagentRun(agent, helper, runs, chat(helper, "web", null), _ -> {});
        subagentRun(agent, helper, runs, chat(helper, "web", null), r -> r.runtime = "acp");
        subagentRun(agent, helper, runs, chat(helper, "web", null), r -> ended(r, SubagentRun.Status.COMPLETED, 5, "done"));
        // Seeded waiting: the scheduler is inert in test mode, nothing in this test dispatches, and cleanUp deletes it.
        scrapeJob(agent, scrapes, "https://waiting.test/", j -> j.state = ScrapeJob.State.PENDING);
        scrapeJob(agent, scrapes, "https://crawling.test/", j -> {
            j.state = ScrapeJob.State.RUNNING;
            j.startedAt = NOW.minusSeconds(5);
        });
        scrapeJob(agent, stalled, "https://paused.test/", j -> j.state = ScrapeJob.State.PAUSED);
        scrapeJob(agent, stalled, "https://interrupted.test/", j -> j.state = ScrapeJob.State.INTERRUPTED);
        scrapeJob(agent, stalled, "https://done.test/", j -> ended(j, ScrapeJob.State.SUCCEEDED, 5, null, null));
        taskRun(task(agent, "asked", null, null), r -> r.ranFromConversationId = ranFrom);
        taskRun(task(agent, "asked-before", null, null), r -> ended(r, ranFrom, TaskRun.Status.COMPLETED, 5, null, "ok"));
        taskRun(task(agent, "nudge", "web:" + ranFrom, "reminder"), r -> r.ranFromConversationId = ranFrom);
        taskRun(task(agent, "to-web", "web:" + webTarget, null), _ -> {});
        taskRun(task(agent, "to-telegram", "Telegram:778", null), _ -> {});

        var going = going(mine, EVERYONE);

        assertEquals(Map.of(runs, 2, scrapes, 2, ranFrom, 1, webTarget, 1, telegram, 1), going);
        // One rule: the count is the conversation's own listing of running work, less what is paused.
        for (var chat : mine) {
            var listed = listing(chat, EVERYONE).running().stream().filter(i -> i.status() != Status.PAUSED).count();
            assertEquals(listed, (long) going.getOrDefault(chat, 0), "conversation " + chat);
        }
    }

    @Test
    void goingPinnedToAnAgentCountsOnlyTheWorkThatAgentOwns() {
        var agent = agent("bw-going-owner");
        var other = agent("bw-going-other");
        var chat = chat(agent, "web", null);
        subagentRun(agent, other, chat, chat(other, "web", null), _ -> {});
        subagentRun(other, agent, chat, chat(agent, "web", null), _ -> {});
        scrapeJob(other, chat, "https://others.test/", j -> {
            j.state = ScrapeJob.State.RUNNING;
            j.startedAt = NOW.minusSeconds(5);
        });
        taskRun(task(other, "others-task", "web:" + chat, null), _ -> {});

        assertEquals(Map.of(chat, 4), going(List.of(chat), EVERYONE));
        assertEquals(Map.of(chat, 1), going(List.of(chat), agent.id));
        assertEquals(Map.of(chat, 3), going(List.of(chat), other.id));
    }

    // ==================== how ended work is shown ====================

    @Test
    void workThatEndedLeavesTheRunningListAndShowsHowItEndedLatestFirst() {
        var agent = agent("bw-ended");
        var helper = agent("bw-ended-helper");
        var chat = chat(agent, "web", null);
        var helperChat = chat(helper, "subagent", null);

        var failed = subagentRun(agent, helper, chat, helperChat, r -> ended(r, SubagentRun.Status.FAILED, 50,
                "The provider refused the request.\n\tat llm.Provider.call(Provider.java:12)"));
        var completed = subagentRun(agent, helper, chat, helperChat, r -> ended(r, SubagentRun.Status.COMPLETED, 49,
                "Here is the summary you asked for."));
        var killed = subagentRun(agent, helper, chat, helperChat, r -> ended(r, SubagentRun.Status.KILLED, 48,
                "Killed by operator"));
        var timedOut = subagentRun(agent, helper, chat, helperChat, r -> ended(r, SubagentRun.Status.TIMEOUT, 47,
                "Timed out after 300 s"));
        var cancelledScrape = scrapeJob(agent, chat, "https://stopped.test/", j -> ended(j, ScrapeJob.State.CANCELLED, 40,
                "stopped on request", null));
        var failedScrape = scrapeJob(agent, chat, "https://failed.test/", j -> ended(j, ScrapeJob.State.FAILED, 39,
                null, "No page could be read: the starting page was blocked (TURNSTILE)."));
        var doneScrape = scrapeJob(agent, chat, "https://done.test/", j -> {
            ended(j, ScrapeJob.State.SUCCEEDED, 38, "page budget (10) reached", null);
            j.summary = "Scraped 10 pages from https://done.test/ (depth \u2264 1, same host only)\nRefused 1 link:\n";
        });
        var task = task(agent, "ended-task", null, null);
        var failedRun = taskRun(task, r -> ended(r, chat, TaskRun.Status.FAILED, 30, "Connection reset", null));
        var cancelledRun = taskRun(task, r -> ended(r, chat, TaskRun.Status.CANCELLED, 29, null, "Canceled by operator"));
        var completedRun = taskRun(task, r -> ended(r, chat, TaskRun.Status.COMPLETED, 28, null, "All good.\nThree checks ran."));
        var timedOutRun = taskRun(task, r -> ended(r, chat, TaskRun.Status.CANCELLED, 27, null,
                TaskFireDeadline.ceilingNote(Duration.ofMinutes(5))));
        var idledOutRun = taskRun(task, r -> ended(r, chat, TaskRun.Status.CANCELLED, 26, null,
                TaskFireDeadline.idleNote(Duration.ofMinutes(10))));

        var listing = listing(chat, EVERYONE);

        assertEquals(List.of(), listing.running());
        assertEquals(List.of(
                // Under "Timed out", the deadline's note names its limit without the "Canceled:" that would contradict it.
                endedRow(Kind.TASK, idledOutRun, Status.TIMED_OUT, "CANCELLED", 26, "No activity for 600 seconds"),
                endedRow(Kind.TASK, timedOutRun, Status.TIMED_OUT, "CANCELLED", 27,
                        "Exceeded max run duration of 300 seconds"),
                endedRow(Kind.TASK, completedRun, Status.COMPLETED, "COMPLETED", 28, "All good."),
                endedRow(Kind.TASK, cancelledRun, Status.STOPPED, "CANCELLED", 29, "Canceled by operator"),
                endedRow(Kind.TASK, failedRun, Status.FAILED, "FAILED", 30, "Connection reset"),
                endedRow(Kind.SCRAPE, doneScrape, Status.COMPLETED, "SUCCEEDED", 38,
                        "Scraped 10 pages from https://done.test/ (depth \u2264 1, same host only)"),
                endedRow(Kind.SCRAPE, failedScrape, Status.FAILED, "FAILED", 39,
                        "No page could be read: the starting page was blocked (TURNSTILE)."),
                endedRow(Kind.SCRAPE, cancelledScrape, Status.STOPPED, "CANCELLED", 40, "stopped on request"),
                endedRow(Kind.SUBAGENT, timedOut, Status.TIMED_OUT, "TIMEOUT", 47, "Timed out after 300 s"),
                endedRow(Kind.SUBAGENT, killed, Status.STOPPED, "KILLED", 48, "Killed by operator"),
                endedRow(Kind.SUBAGENT, completed, Status.COMPLETED, "COMPLETED", 49, "Here is the summary you asked for."),
                endedRow(Kind.SUBAGENT, failed, Status.FAILED, "FAILED", 50, "The provider refused the request.")),
                listing.ended().stream().map(BackgroundWorkTest::endedRow).toList());
        var subagentRow = listing.ended().stream().filter(i -> i.id().equals(failed) && i.kind() == Kind.SUBAGENT)
                .findFirst().orElseThrow();
        assertEquals(NOW.minusSeconds(50).toString(), subagentRow.endedAt());
        assertEquals(10_000, subagentRow.elapsedMs(), "from its start to its end, not to now");
    }

    @Test
    void anEndedItemIsListedForTenMinutesAfterItEndsAndNotASecondLonger() {
        var agent = agent("bw-window");
        var helper = agent("bw-window-helper");
        var chat = chat(agent, "web", null);
        var helperChat = chat(helper, "subagent", null);
        var task = task(agent, "window-task", null, null);

        var subagentAtEdge = subagentRun(agent, helper, chat, helperChat, r -> ended(r, SubagentRun.Status.COMPLETED, 600, "ok"));
        subagentRun(agent, helper, chat, helperChat, r -> ended(r, SubagentRun.Status.COMPLETED, 601, "ok"));
        var scrapeAtEdge = scrapeJob(agent, chat, "https://edge.test/", j -> ended(j, ScrapeJob.State.SUCCEEDED, 600, null, null));
        scrapeJob(agent, chat, "https://gone.test/", j -> ended(j, ScrapeJob.State.SUCCEEDED, 601, null, null));
        var taskAtEdge = taskRun(task, r -> ended(r, chat, TaskRun.Status.COMPLETED, 600, null, null));
        taskRun(task, r -> ended(r, chat, TaskRun.Status.COMPLETED, 601, null, null));

        assertEquals(Duration.ofMinutes(10), BackgroundWork.ENDED_WINDOW);
        var ended = listing(chat, EVERYONE).ended();
        // Ended at the same instant, so ordered by kind.
        assertEquals(List.of(Kind.SUBAGENT + "#" + subagentAtEdge, Kind.SCRAPE + "#" + scrapeAtEdge, Kind.TASK + "#" + taskAtEdge),
                ended.stream().map(i -> i.kind() + "#" + i.id()).toList());
    }

    @Test
    void eachKindListsItsHundredLatestEndedItemsAndNoEndedItemCrowdsOutRunningWork() {
        var agent = agent("bw-limit");
        var helper = agent("bw-limit-helper");
        var chat = chat(agent, "web", null);
        var helperChat = chat(helper, "subagent", null);
        // Started before the running run, so a cap applied to every item in start order would keep them and drop it.
        var endedLatestFirst = Tx.run(() -> {
            var ids = new ArrayList<Long>();
            IntStream.range(0, BackgroundWork.MAX_PER_KIND).forEach(i -> {
                var run = newRun(agent, helper, chat, helperChat);
                run.status = SubagentRun.Status.COMPLETED;
                run.startedAt = NOW.minusSeconds(300);
                run.endedAt = NOW.minusMillis(10_000L + i * 100L);
                run.save();
                ids.add(run.id);
            });
            return ids;
        });
        var running = subagentRun(agent, helper, chat, helperChat, r -> r.startedAt = NOW.minusSeconds(5));

        var atCap = listing(chat, EVERYONE);
        assertEquals(List.of(running), ids(atCap.running()));
        assertEquals(endedLatestFirst, ids(atCap.ended()));

        var latest = subagentRun(agent, helper, chat, helperChat, r -> ended(r, SubagentRun.Status.FAILED, 1, "no"));
        var overCap = listing(chat, EVERYONE);
        assertEquals(List.of(running), ids(overCap.running()));
        var expected = new ArrayList<Long>();
        expected.add(latest);
        expected.addAll(endedLatestFirst.subList(0, BackgroundWork.MAX_PER_KIND - 1));
        assertEquals(expected, ids(overCap.ended()), "the earliest ended leaves first");
    }

    @Test
    void anOutcomeIsItsFirstLineMaskedAndCutTo200Characters() {
        var agent = agent("bw-outcome");
        var helper = agent("bw-outcome-helper");
        var chat = chat(agent, "web", null);
        var helperChat = chat(helper, "subagent", null);
        var exactly200 = "a".repeat(200);
        var over200 = "b".repeat(201);

        var masked = subagentRun(agent, helper, chat, helperChat, r -> ended(r, SubagentRun.Status.FAILED, 10,
                "\n  fetch failed: https://x.example.com/api?apikey=abc123secret&page=2  \nsecond line"));
        var fits = subagentRun(agent, helper, chat, helperChat, r -> ended(r, SubagentRun.Status.FAILED, 11, exactly200));
        var cut = subagentRun(agent, helper, chat, helperChat, r -> ended(r, SubagentRun.Status.FAILED, 12, over200));
        var blank = subagentRun(agent, helper, chat, helperChat, r -> ended(r, SubagentRun.Status.FAILED, 13, "  \n "));

        var outcomes = new LinkedHashMap<Long, String>();
        for (var item : listing(chat, EVERYONE).ended()) outcomes.put(item.id(), item.outcome());
        var expected = new LinkedHashMap<Long, String>();
        expected.put(masked, "fetch failed: https://x.example.com/api?apikey=[redacted]&page=2");
        expected.put(fits, exactly200);
        expected.put(cut, "b".repeat(200) + "…");
        expected.put(blank, null);
        assertEquals(expected, outcomes);
    }

    // ==================== announcements ====================

    @Test
    void aSubagentRunsStartAndEndAreAnnouncedToTheChatThatStartedIt() {
        var agent = agent("bw-sub-bus");
        var helper = agent("bw-sub-bus-helper");
        var chat = chat(agent, "web", null);
        var helperChat = chat(helper, "subagent", null);
        var heard = listen(Set.of(chat, helperChat));
        try {
            var plain = subagentRun(agent, helper, chat, helperChat, _ -> {});
            var coding = subagentRun(agent, helper, chat, helperChat, r -> r.runtime = "acp");
            for (var id : List.of(plain, coding)) {
                SubagentRegistry.publishRunEvent(NotificationBus.BUS_SUBAGENT_RUN_STARTED,
                        Tx.run(() -> (SubagentRun) SubagentRun.findById(id)));
            }
            SubagentRegistry.kill(plain, "Stopped from the chat");

            assertEquals(List.of(
                    chat + " SUBAGENT " + plain + " RUNNING",
                    chat + " CODING " + coding + " RUNNING",
                    chat + " SUBAGENT " + plain + " STOPPED"), heard.events());
        } finally {
            heard.stop();
        }
    }

    @Test
    void aRunATaskFireStartedIsAnnouncedToNoChat() {
        var agent = agent("bw-fire-bus");
        var helper = agent("bw-fire-bus-helper");
        var helperChat = chat(helper, "subagent", null);
        var fire = taskRun(task(agent, "fire", null, null), _ -> {});
        var heard = listenToAll();
        try {
            var id = Tx.run(() -> {
                var run = newRun(agent, helper, null, helperChat);
                run.parentTaskRun = TaskRun.findById(fire);
                run.save();
                return run.id;
            });
            SubagentRegistry.publishRunEvent(NotificationBus.BUS_SUBAGENT_RUN_STARTED,
                    Tx.run(() -> (SubagentRun) SubagentRun.findById(id)));

            assertEquals(List.of(), heard.eventsAbout(Kind.SUBAGENT, id));
        } finally {
            heard.stop();
        }
    }

    @Test
    void aScrapeJobAnnouncesEachStepAndShowsItIsStoppingUntilItsCrawlWindsDown() throws Exception {
        var agent = agent("bw-scrape-bus");
        var chat = chat(agent, "web", null);
        var heard = listen(Set.of(chat));
        try {
            var crawl = new HeldCrawl();
            var id = Tx.run(() -> ScrapeJobService.submitForTest(agent, chat, request("https://held.test/"), false,
                    crawl, (_, _, _, _) -> {}).id);
            liveJobs.add(id);
            assertTrue(crawl.started.await(WAIT.toSeconds(), TimeUnit.SECONDS));
            awaitHeard(heard, "the job is announced waiting, then running",
                    chat + " SCRAPE " + id + " WAITING",
                    chat + " SCRAPE " + id + " RUNNING");

            assertEquals(ScrapeJobService.CancelResult.STOPPING, Tx.run(() -> ScrapeJobService.cancel(id)));
            var stopping = Tx.run(() -> BackgroundWork.of(Conversation.findById(chat), NOW, EVERYONE)).running();
            assertEquals(List.of("SCRAPE#" + id + " RUNNING stopping=true"),
                    stopping.stream().map(i -> i.kind() + "#" + i.id() + " " + i.status() + " stopping=" + i.stopping()).toList());

            crawl.release.countDown();
            awaitHeard(heard, "the job is announced stopped",
                    chat + " SCRAPE " + id + " WAITING",
                    chat + " SCRAPE " + id + " RUNNING",
                    chat + " SCRAPE " + id + " RUNNING",
                    chat + " SCRAPE " + id + " STOPPED");
            var ended = Tx.run(() -> BackgroundWork.of(Conversation.findById(chat), AppClock.now(), EVERYONE));
            assertEquals(List.of(), ended.running());
            assertEquals(List.of("SCRAPE#" + id + " STOPPED stopped on request stopping=false"),
                    ended.ended().stream().map(i -> i.kind() + "#" + i.id() + " " + i.status() + " " + i.outcome()
                            + " stopping=" + i.stopping()).toList());
        } finally {
            heard.stop();
        }
    }

    @Test
    void aTaskRunIsAnnouncedToEveryChatItIsWorkOfWhenItStartsAndWhenItEnds() {
        var agent = agent("bw-task-bus");
        var ranFrom = chat(agent, "web", null);
        var target = chat(agent, "web", null);
        var bystander = chat(agent, "web", null);
        var heard = listen(Set.of(ranFrom, target, bystander));
        try {
            var run = taskRun(task(agent, "announced", "web:" + target, null), r -> r.ranFromConversationId = ranFrom);
            // A reminder's fire is listed in no chat, so it is announced to none.
            var reminder = taskRun(task(agent, "nudge", "web:" + target, "reminder"), r -> r.ranFromConversationId = ranFrom);
            var cut = taskRun(task(agent, "cut-off", null, null), r -> r.ranFromConversationId = ranFrom);

            BackgroundWork.announceTaskRun(run);
            BackgroundWork.announceTaskRun(reminder);
            new TaskRunSink(Tx.run(() -> (TaskRun) TaskRun.findById(run))).onComplete("done");
            var cutSink = new TaskRunSink(Tx.run(() -> (TaskRun) TaskRun.findById(cut)));
            cutSink.onCancelled(TaskFireDeadline.idleNote(Duration.ofMinutes(10)), true);
            // A second close of a run already closed changes nothing, so it is announced to no chat.
            cutSink.onCancelled("Canceled by operator", false);
            BackgroundWork.announceTaskRun(999_999_999L);

            assertEquals(List.of(
                    ranFrom + " TASK " + run + " RUNNING",
                    target + " TASK " + run + " RUNNING",
                    ranFrom + " TASK " + run + " COMPLETED",
                    target + " TASK " + run + " COMPLETED",
                    ranFrom + " TASK " + cut + " TIMED_OUT"), heard.events());
        } finally {
            heard.stop();
        }
    }

    @Test
    void aTaskRunDeliveringToAChannelIsAnnouncedToThatPeersChatOfItsOwnAgentAlone() {
        var agent = agent("bw-task-bus-tg");
        var other = agent("bw-task-bus-tg-other");
        var telegram = chat(agent, "telegram", "777");
        // The same peer id under another agent's binding is another chat.
        var othersTelegram = chat(other, "telegram", "777");
        var otherPeer = chat(agent, "telegram", "778");
        var heard = listen(Set.of(telegram, othersTelegram, otherPeer));
        try {
            var run = taskRun(task(agent, "to-telegram", "telegram:777", null), _ -> {});

            BackgroundWork.announceTaskRun(run);
            new TaskRunSink(Tx.run(() -> (TaskRun) TaskRun.findById(run))).onFailure("boom");

            assertEquals(List.of(telegram + " TASK " + run + " RUNNING", telegram + " TASK " + run + " FAILED"),
                    heard.events());
        } finally {
            heard.stop();
        }
    }

    @Test
    void aTaskFireIsAnnouncedRunningToTheChatItDeliversToAsItStartsThenAsItEnds() {
        // A provider no test configures: the fire closes on the missing-provider reply, with no model call.
        var agent = agent("bw-fire-start", "bw-no-provider");
        var target = chat(agent, "web", null);
        var task = task(agent, "fired", "web:" + target, null);
        var heard = listen(Set.of(target));
        try {
            var run = TaskExecutor.runTask(Tx.run(() -> (Task) Task.findById(task)));

            assertNotNull(run);
            assertEquals(List.of(target + " TASK " + run.id + " RUNNING", target + " TASK " + run.id + " COMPLETED"),
                    heard.events());
        } finally {
            heard.stop();
        }
    }

    @Test
    void aTaskRunAnnouncedFromInsideATransactionIsReadOnlyOnceThatTransactionCommits() {
        var agent = agent("bw-task-bus-tx");
        var chat = chat(agent, "web", null);
        var heard = listen(Set.of(chat));
        try {
            var rolledBack = taskRun(task(agent, "rolled-back", null, null), r -> r.ranFromConversationId = chat);
            assertThrows(IllegalStateException.class, () -> Tx.run(() -> {
                BackgroundWork.announceTaskRun(rolledBack);
                throw new IllegalStateException("the caller's write fails");
            }));

            // As the operator's cancel asks it, inside the request's transaction, which writes after the ask.
            var canceled = taskRun(task(agent, "canceled", null, null), r -> r.ranFromConversationId = chat);
            Tx.run(() -> {
                BackgroundWork.announceTaskRun(canceled);
                TaskRun row = TaskRun.findById(canceled);
                row.status = TaskRun.Status.CANCELLED;
                row.outputSummary = "Canceled by operator";
                row.save();
            });
            awaitHeard(heard,
                    "the cancel is announced as it committed, and the transaction that rolled back announces nothing",
                    chat + " TASK " + canceled + " STOPPED");
        } finally {
            heard.stop();
        }
    }

    @Test
    void aScrapeJobNoCrawlHoldsIsAnnouncedPausedThenStopped() {
        var agent = agent("bw-scrape-idle");
        var chat = chat(agent, "web", null);
        // RUNNING with no crawl in this process, as a restart leaves a job: pausing it needs no crawl to wind down.
        var id = scrapeJob(agent, chat, "https://idle.test/", j -> {
            j.state = ScrapeJob.State.RUNNING;
            j.startedAt = NOW.minusSeconds(5);
        });
        var heard = listen(Set.of(chat));
        try {
            assertEquals(ScrapeJobService.PauseResult.PAUSED, ScrapeJobService.pause(id));
            assertEquals(ScrapeJobService.CancelResult.CANCELLED, ScrapeJobService.cancel(id));

            assertEquals(List.of(chat + " SCRAPE " + id + " PAUSED", chat + " SCRAPE " + id + " STOPPED"), heard.events());
        } finally {
            heard.stop();
        }
    }

    @Test
    void aScrapeJobsPauseAtTheEndOfItsCrawlAndItsResumeAreAnnounced() throws Exception {
        var agent = agent("bw-scrape-resume");
        var chat = chat(agent, "web", null);
        var heard = listen(Set.of(chat));
        try {
            var crawl = new GatedCrawl();
            var id = Tx.run(() -> ScrapeJobService.submitForTest(agent, chat, request("https://gated.test/"), false,
                    crawl, (_, _, _, _) -> {}).id);
            liveJobs.add(id);
            assertTrue(crawl.started.tryAcquire(WAIT.toSeconds(), TimeUnit.SECONDS));
            awaitHeard(heard, "the job is announced waiting, then running",
                    chat + " SCRAPE " + id + " WAITING",
                    chat + " SCRAPE " + id + " RUNNING");

            assertEquals(ScrapeJobService.PauseResult.PAUSING, ScrapeJobService.pause(id));
            crawl.go.release();
            awaitHeard(heard, "the job is announced paused once its crawl winds down",
                    chat + " SCRAPE " + id + " WAITING",
                    chat + " SCRAPE " + id + " RUNNING",
                    chat + " SCRAPE " + id + " PAUSED");
            assertEquals(ScrapeJobService.ResumeResult.RESUMED, ScrapeJobService.resume(id));
            assertTrue(crawl.started.tryAcquire(WAIT.toSeconds(), TimeUnit.SECONDS));
            awaitHeard(heard, "the job is announced waiting, then running again",
                    chat + " SCRAPE " + id + " WAITING",
                    chat + " SCRAPE " + id + " RUNNING",
                    chat + " SCRAPE " + id + " PAUSED",
                    chat + " SCRAPE " + id + " WAITING",
                    chat + " SCRAPE " + id + " RUNNING");
        } finally {
            heard.stop();
        }
    }

    @Test
    void aRunningScrapeJobsTimeIsWhatEarlierRunsTookPlusThisRunsEvenOnceARecordedPageRewroteItsRow() throws Exception {
        var agent = agent("bw-scrape-time");
        var chat = chat(agent, "web", null);
        var crawl = new PagedCrawl();
        var id = Tx.run(() -> {
            var job = ScrapeJobService.submitForTest(agent, chat, request("https://paged.test/"), false,
                    crawl, (_, _, _, _) -> {});
            // What earlier runs took, as a resumed job's row holds it when it is queued again.
            job.runtimeMillis = 40_000;
            job.save();
            return job.id;
        });
        liveJobs.add(id);
        assertTrue(crawl.paged.await(WAIT.toSeconds(), TimeUnit.SECONDS));
        var row = Tx.run(() -> (ScrapeJob) ScrapeJob.findById(id));
        assertTrue(row.runtimeMillis >= 40_000 + PagedCrawl.PAGE_AFTER_MS,
                "the page rewrote the row's time to this run's so far: " + row.runtimeMillis);

        var thirtySecondsIn = row.startedAt.plusSeconds(30);
        var running = Tx.run(() -> BackgroundWork.of(Conversation.findById(chat), thirtySecondsIn, EVERYONE)).running();
        assertEquals(List.of("SCRAPE#" + id + " RUNNING " + (40_000 + 30_000)),
                running.stream().map(i -> i.kind() + "#" + i.id() + " " + i.status() + " " + i.elapsedMs()).toList());

        crawl.release.countDown();
        awaitEnded(id);
        var ran = Tx.run(() -> ((ScrapeJob) ScrapeJob.findById(id)).runtimeMillis);
        var ended = Tx.run(() -> BackgroundWork.of(Conversation.findById(chat), AppClock.now(), EVERYONE)).ended();
        assertEquals(List.of("SCRAPE#" + id + " COMPLETED " + ran),
                ended.stream().map(i -> i.kind() + "#" + i.id() + " " + i.status() + " " + i.elapsedMs()).toList(),
                "an ended job's time is the one its row recorded");
    }

    @Test
    void aScrapeRunAgainCountsFromWhenThatRunWasAskedFor() throws Exception {
        var agent = agent("bw-scrape-again");
        var chat = chat(agent, "web", null);
        var longAgo = AppClock.now().minus(Duration.ofDays(3));
        var id = Tx.run(() -> {
            var job = new ScrapeJob();
            job.agent = Agent.findById(agent.id);
            job.url = "https://again.test/";
            job.options = "{\"url\":\"https://again.test/\"}";
            job.state = ScrapeJob.State.SUCCEEDED;
            job.createdAt = longAgo;
            return job.<ScrapeJob>save().id;
        });
        liveJobs.add(id);
        var second = new HeldCrawl();
        assertEquals(ScrapeJobService.AgainResult.QUEUED, Tx.run(() -> ScrapeJobService.runAgainForTest(id, chat,
                request("https://again.test/"), false, second, (_, _, _, _) -> {})));
        assertTrue(second.started.await(WAIT.toSeconds(), TimeUnit.SECONDS));

        var asked = Tx.run(() -> ScrapeJob.<ScrapeJob>findById(id).askedAt);
        assertTrue(asked.isAfter(longAgo.plus(Duration.ofDays(2))), "the run was asked for now: " + asked);
        var running = Tx.run(() -> BackgroundWork.of(Conversation.findById(chat), AppClock.now(), EVERYONE)).running();
        assertEquals(List.of(id + " " + asked), running.stream().map(i -> i.id() + " " + i.startedAt()).toList());
    }

    // ==================== the runs a chat waits for (JF-1847) ====================

    @Test
    void onlyARunTheTurnWaitsForSaysTheChatWaitsAndOnlyWhileTheWaitLasts() {
        var agent = agent("bw-wait");
        var helper = agent("bw-wait-helper");
        var chat = chat(agent, "web", null);
        var helperChat = chat(helper, "subagent", null);
        var held = subagentRun(agent, helper, chat, helperChat, r -> r.startedAt = NOW.minusSeconds(60));
        var free = subagentRun(agent, helper, chat, helperChat, r -> r.startedAt = NOW.minusSeconds(30));
        var done = subagentRun(agent, helper, chat, helperChat, r -> {
            r.status = SubagentRun.Status.COMPLETED;
            r.endedAt = NOW.minusSeconds(1);
        });

        try (var _ = SubagentRegistry.turnWaitsFor(List.of(held, done))) {
            assertEquals(List.of(held + " true", free + " false"), waits(listing(chat, EVERYONE).running()));
            assertEquals(List.of(done + " false"), waits(listing(chat, EVERYONE).ended()), "an ended run holds nothing up");
        }

        assertEquals(List.of(held + " false", free + " false"), waits(listing(chat, EVERYONE).running()));
    }

    @Test
    void aRunTwoOverlappingWaitsHoldIsWaitedForUntilTheLastEnds() {
        var agent = agent("bw-overlap");
        var helper = agent("bw-overlap-helper");
        var chat = chat(agent, "web", null);
        var held = subagentRun(agent, helper, chat, chat(helper, "subagent", null), _ -> {});

        try (var _ = SubagentRegistry.turnWaitsFor(List.of(held))) {
            try (var _ = SubagentRegistry.turnWaitsFor(List.of(held))) {
                assertEquals(List.of(held + " true"), waits(listing(chat, EVERYONE).running()));
            }
            assertEquals(List.of(held + " true"), waits(listing(chat, EVERYONE).running()));
        }

        assertEquals(List.of(held + " false"), waits(listing(chat, EVERYONE).running()));
    }

    @Test
    void aWaitIsAnnouncedAsItStartsAndAsItEndsForARunStillWorking() {
        var agent = agent("bw-wait-bus");
        var helper = agent("bw-wait-bus-helper");
        var chat = chat(agent, "web", null);
        var helperChat = chat(helper, "subagent", null);
        var working = subagentRun(agent, helper, chat, helperChat, _ -> {});
        var finishing = subagentRun(agent, helper, chat, helperChat, _ -> {});
        var finishes = new CompletableFuture<Void>();
        SubagentRegistry.register(working, new CompletableFuture<>());
        SubagentRegistry.register(finishing, finishes);
        var heard = listen(Set.of(chat));
        try {
            try (var _ = SubagentRegistry.turnWaitsFor(List.of(working))) {
                awaitHeard(heard, "the wait starts", chat + " SUBAGENT " + working + " RUNNING");
            }
            awaitHeard(heard, "the turn stops waiting for a run that goes on", chat + " SUBAGENT " + working + " RUNNING",
                    chat + " SUBAGENT " + working + " RUNNING");

            try (var _ = SubagentRegistry.turnWaitsFor(List.of(finishing))) {
                finishes.complete(null);
            }
            try (var _ = SubagentRegistry.turnWaitsFor(List.of(working))) {
                awaitHeard(heard, "a finished run's wait ends unannounced, as the write of its end says so",
                        chat + " SUBAGENT " + working + " RUNNING", chat + " SUBAGENT " + working + " RUNNING",
                        chat + " SUBAGENT " + finishing + " RUNNING", chat + " SUBAGENT " + working + " RUNNING");
            }
        } finally {
            heard.stop().run();
            SubagentRegistry.unregister(working);
            SubagentRegistry.unregister(finishing);
        }
    }

    @Test
    void theUnattendedCountLeavesOutTheRunsAChatsTurnWaitsFor() {
        var agent = agent("bw-unattended");
        var helper = agent("bw-unattended-helper");
        var helperChat = chat(helper, "subagent", null);
        var mixed = chat(agent, "web", null);
        var onlyHeld = chat(agent, "web", "bw-only-held");
        var heldBesideOthers = subagentRun(agent, helper, mixed, helperChat, _ -> {});
        subagentRun(agent, helper, mixed, helperChat, _ -> {});
        scrapeJob(agent, mixed, "https://unattended.test/", j -> j.state = ScrapeJob.State.RUNNING);
        var heldAlone = subagentRun(agent, helper, onlyHeld, helperChat, _ -> {});
        var chats = List.of(mixed, onlyHeld);

        try (var _ = SubagentRegistry.turnWaitsFor(List.of(heldBesideOthers, heldAlone))) {
            assertEquals(Map.of(mixed, 2), unattended(chats, EVERYONE));
            assertEquals(Map.of(mixed, 2), unattended(chats, agent.id));
            assertEquals(Map.of(), unattended(chats, helper.id), "another agent's work is not the caller's to count");
            assertEquals(Map.of(mixed, 3, onlyHeld, 1), going(chats, EVERYONE), "both chats still count as active");
        }

        assertEquals(Map.of(mixed, 3, onlyHeld, 1), unattended(chats, EVERYONE));
    }

    // ==================== fixtures ====================

    private Agent agent(String prefix) {
        return agent(prefix, "openrouter");
    }

    private Agent agent(String prefix, String provider) {
        var name = prefix + "-" + (System.nanoTime() % 1_000_000_000L);
        var agent = Tx.run(() -> AgentService.create(name, provider, "gpt-4.1"));
        agents.add(agent);
        return agent;
    }

    private static Long chat(Agent agent, String channel, String peer) {
        return Tx.run(() -> ConversationService.create(Agent.findById(agent.id), channel, peer).id);
    }

    /** {@link BackgroundWork#goingByConversation}, kept to {@code chats}: earlier classes' rows stay in the database. */
    private static Map<Long, Integer> going(List<Long> chats, Long owner) {
        var all = Tx.run(() -> BackgroundWork.goingByConversation(owner));
        return chats.stream().filter(all::containsKey)
                .collect(Collectors.toUnmodifiableMap(Function.identity(), all::get, (_, last) -> last));
    }

    private static Map<Long, Integer> unattended(List<Long> chats, Long owner) {
        var all = Tx.run(() -> BackgroundWork.unattendedByConversation(owner));
        return chats.stream().filter(all::containsKey)
                .collect(Collectors.toUnmodifiableMap(Function.identity(), all::get, (_, last) -> last));
    }

    private static List<String> waits(List<Item> items) {
        return items.stream().map(i -> i.id() + " " + i.chatWaits()).toList();
    }

    private static BackgroundWork.Listing listing(Long chat, Long owner) {
        return Tx.run(() -> BackgroundWork.of(Conversation.findById(chat), NOW, owner));
    }

    private static List<Long> ids(List<Item> items) {
        return items.stream().map(Item::id).toList();
    }

    private static List<String> keys(List<Item> items) {
        return items.stream().map(i -> i.kind() + "#" + i.id()).toList();
    }

    private static SubagentRun newRun(Agent parent, Agent child, Long parentChat, Long childChat) {
        var run = new SubagentRun();
        run.parentAgent = Agent.findById(parent.id);
        run.childAgent = Agent.findById(child.id);
        run.parentConversation = parentChat == null ? null : Conversation.findById(parentChat);
        run.childConversation = Conversation.findById(childChat);
        run.startedAt = NOW.minusSeconds(1);
        return run;
    }

    private static Long subagentRun(Agent parent, Agent child, Long parentChat, Long childChat, Consumer<SubagentRun> setup) {
        return Tx.run(() -> {
            var run = newRun(parent, child, parentChat, childChat);
            setup.accept(run);
            run.save();
            return run.id;
        });
    }

    private static Long scrapeJob(Agent agent, Long chat, String url, Consumer<ScrapeJob> setup) {
        return Tx.run(() -> {
            var job = new ScrapeJob();
            job.agent = Agent.findById(agent.id);
            job.conversation = Conversation.findById(chat);
            job.url = url;
            job.options = request(url).toJson().toString();
            job.createdAt = NOW.minusSeconds(100);
            setup.accept(job);
            job.save();
            return job.id;
        });
    }

    private static Long task(Agent agent, String name, String delivery, String payloadType) {
        return Tx.run(() -> {
            var task = new Task();
            task.agent = Agent.findById(agent.id);
            task.name = name;
            task.description = name;
            task.type = Task.Type.CRON;
            task.cronExpression = "0 0 9 * * *";
            task.status = Task.Status.ACTIVE;
            task.delivery = delivery;
            task.payloadType = payloadType;
            task.createdAt = NOW;
            task.updatedAt = NOW;
            task.save();
            return task.id;
        });
    }

    private static Long taskRun(Long taskId, Consumer<TaskRun> setup) {
        return Tx.run(() -> {
            var run = new TaskRun();
            run.task = Task.findById(taskId);
            run.startedAt = NOW.minusSeconds(1);
            run.status = TaskRun.Status.RUNNING;
            setup.accept(run);
            run.save();
            return run.id;
        });
    }

    private static TaskRun taskRunOf(TaskRun.Status status, String summary) {
        var run = new TaskRun();
        run.status = status;
        run.outputSummary = summary;
        return run;
    }

    /** Ended {@code secondsAgo} before {@link #NOW}, ten seconds after it started. */
    private static void ended(SubagentRun run, SubagentRun.Status status, int secondsAgo, String outcome) {
        run.status = status;
        run.startedAt = NOW.minusSeconds(secondsAgo + 10L);
        run.endedAt = NOW.minusSeconds(secondsAgo);
        run.outcome = outcome;
    }

    private static void ended(ScrapeJob job, ScrapeJob.State state, int secondsAgo, String stopReason, String error) {
        job.state = state;
        job.createdAt = NOW.minusSeconds(secondsAgo + 10L);
        job.startedAt = job.createdAt;
        job.completedAt = NOW.minusSeconds(secondsAgo);
        job.runtimeMillis = 10_000;
        job.stopReason = stopReason;
        job.errorMessage = error;
    }

    private static void ended(TaskRun run, Long ranFrom, TaskRun.Status status, int secondsAgo, String error, String summary) {
        run.ranFromConversationId = ranFrom;
        run.status = status;
        run.startedAt = NOW.minusSeconds(secondsAgo + 10L);
        run.completedAt = NOW.minusSeconds(secondsAgo);
        run.durationMs = 10_000L;
        run.error = error;
        run.outputSummary = summary;
    }

    private static String endedRow(Kind kind, Long id, Status status, String recorded, int secondsAgo, String outcome) {
        return kind + "#" + id + " " + status + "/" + recorded + " ended " + NOW.minusSeconds(secondsAgo)
                + " after 10000 ms: " + outcome;
    }

    private static String endedRow(Item item) {
        return item.kind() + "#" + item.id() + " " + item.status() + "/" + item.recordedStatus() + " ended "
                + item.endedAt() + " after " + item.elapsedMs() + " ms: " + item.outcome();
    }

    private static ScrapeJobRequest request(String url) {
        return ScrapeJobRequest.forOperator(JsonParser.parseString(
                "{\"url\":\"%s\",\"maxPages\":10,\"maxDepth\":1}".formatted(url)).getAsJsonObject());
    }

    /** Holds its job RUNNING, whatever stop is asked, until the test releases it. */
    private final class HeldCrawl implements ScrapeJobService.Crawler {
        final CountDownLatch started = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);

        HeldCrawl() {
            releases.add(release);
        }

        @Override
        public WebScrapeTool.JobCrawl crawl(ScrapeJobRequest request, CrawlListener listener, CrawlListener.Resume resume) {
            started.countDown();
            try {
                if (!release.await(WAIT.toSeconds(), TimeUnit.SECONDS)) fail("the test never released the crawl");
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            }
            return new WebScrapeTool.JobCrawl("Scraped 0 pages\n", null, null);
        }
    }

    /** Records one page partway into its run, then holds its job RUNNING until the test releases it. */
    private final class PagedCrawl implements ScrapeJobService.Crawler {
        /**
         * How far into the run the page lands. The listener times a run on {@code System.nanoTime}, which no test clock
         * binds, so the run must really last this long for the page to write a time the row did not have.
         */
        static final long PAGE_AFTER_MS = 50;
        final CountDownLatch paged = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);

        PagedCrawl() {
            releases.add(release);
        }

        @Override
        public WebScrapeTool.JobCrawl crawl(ScrapeJobRequest request, CrawlListener listener, CrawlListener.Resume resume) {
            try {
                // Real time, not a latch: see PAGE_AFTER_MS.
                SimulatedDelay.of(PAGE_AFTER_MS);
                var url = request.url().toString();
                listener.page(new CrawlListener.Page(url, url, 0, ScrapeRung.PLAIN, ScrapeReason.OK, "# Paged", null));
                paged.countDown();
                if (!release.await(WAIT.toSeconds(), TimeUnit.SECONDS)) fail("the test never released the crawl");
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            }
            return new WebScrapeTool.JobCrawl("Scraped 1 page\n", null, null);
        }
    }

    /** Holds each crawl until the test lets one go; a crawl let go has read nothing. */
    private final class GatedCrawl implements ScrapeJobService.Crawler {
        final Semaphore started = new Semaphore(0);
        final Semaphore go = new Semaphore(0);

        GatedCrawl() {
            gates.add(go);
        }

        @Override
        public WebScrapeTool.JobCrawl crawl(ScrapeJobRequest request, CrawlListener listener, CrawlListener.Resume resume) {
            started.release();
            try {
                if (!go.tryAcquire(WAIT.toSeconds(), TimeUnit.SECONDS)) fail("the test never let the crawl go");
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            }
            return new WebScrapeTool.JobCrawl("Scraped 0 pages\n", null, null);
        }
    }

    /** The background-work announcements about the given chats, as {@code "<chat> <kind> <id> <status>"}. */
    private record Heard(List<String> all, Runnable stop) {
        List<String> events() {
            return List.copyOf(all);
        }

        List<String> eventsAbout(Kind kind, Long id) {
            return all.stream().filter(e -> e.contains(" " + kind + " " + id + " ")).toList();
        }
    }

    private static Heard listen(Set<Long> chats) {
        var heard = new CopyOnWriteArrayList<String>();
        var stop = NotificationBus.subscribeEvents((type, data) -> {
            if (NotificationBus.BUS_CONVERSATION_BACKGROUND_WORK.equals(type) && chats.contains(data.get("conversationId"))) {
                heard.add(data.get("conversationId") + " " + data.get("kind") + " " + data.get("id") + " " + data.get("status"));
            }
        });
        return new Heard(heard, stop);
    }

    private static Heard listenToAll() {
        var heard = new CopyOnWriteArrayList<String>();
        var stop = NotificationBus.subscribeEvents((type, data) -> {
            if (NotificationBus.BUS_CONVERSATION_BACKGROUND_WORK.equals(type)) {
                heard.add(data.get("conversationId") + " " + data.get("kind") + " " + data.get("id") + " " + data.get("status"));
            }
        });
        return new Heard(heard, stop);
    }

    private static void awaitHeard(Heard heard, String what, String... events) {
        AwaitFixture.await().untilAsserted(() -> assertEquals(List.of(events), heard.events(), what));
    }

    private static void awaitEnded(Long jobId) {
        AwaitFixture.await().untilAsserted(() -> {
            var state = Tx.run(() -> ((ScrapeJob) ScrapeJob.findById(jobId)).state);
            assertTrue(state.terminal(), () -> "job " + jobId + " ends, but is " + state);
        });
    }
}
