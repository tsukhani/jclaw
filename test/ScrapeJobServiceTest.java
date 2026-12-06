import agents.BackgroundCompletion;
import agents.CurrentTimeInjector;
import agents.QueueDrainOrchestrator;
import channels.ChannelTransport;
import channels.TelegramChannel;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpServer;
import llm.LlmResilience;
import llm.ProviderRegistry;
import models.Agent;
import models.Conversation;
import models.Message;
import models.MessageRole;
import models.ScrapeJob;
import models.ScrapeJobPage;
import models.TelegramBinding;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import services.AgentService;
import services.ConfigService;
import services.ConversationQueue;
import services.ConversationService;
import services.Tx;
import services.scrape.ScrapeJobService;
import services.scrape.ScrapeReason;
import services.scrape.ScrapeRung;
import tools.WebScrapeTool;
import tools.scrape.CrawlListener;
import tools.scrape.PageHarvest;
import tools.scrape.ScrapeJobRequest;
import tools.scrape.WebScrapeSettings;
import utils.CircuitBreakers;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

/**
 * Background scrape jobs (JCLAW-1272), driven through {@link ScrapeJobService} with a crawler each
 * test supplies, so no page is fetched; the one test that runs a completion turn calls a stub model on a local port.
 *
 * <p>No {@code Fixtures.deleteDatabase()}: every row here belongs to an agent this class creates,
 * so no earlier class's rows reach an assertion. Setup and reads commit in a transaction of their own,
 * because a job runs on its own thread and sees only what has been committed.
 */
class ScrapeJobServiceTest extends UnitTest {

    private static final Duration WAIT = Duration.ofSeconds(20);
    private static final String MODEL = "scrape-reply-model";
    private static final ScrapeJobService.CompletionTurn NO_TURN = (agent, conversation, notice, owner) -> {};
    private static final String JOB_FINISHED = "Background scrape job 1 finished.";

    private final List<Agent> agents = new ArrayList<>();
    private final List<CountDownLatch> releases = new ArrayList<>();

    @AfterEach
    void cleanUp() throws Exception {
        releases.forEach(CountDownLatch::countDown);
        for (var agent : agents) {
            await(() -> Tx.run(() -> ScrapeJob.count("agent.id = ?1 AND state IN (?2, ?3)", agent.id,
                    ScrapeJob.State.PENDING, ScrapeJob.State.RUNNING)) == 0, "the agent's jobs end");
            Tx.run(() -> {
                Agent row = Agent.findById(agent.id);
                if (row != null) AgentService.delete(row);
                return null;
            });
            deleteTree(AgentService.workspacePath(agent.name));
        }
    }

    // ==================== pages and outcome ====================

    @Test
    void aJobRecordsEachPageAsItLandsAndWritesItsFiles() throws Exception {
        var agent = agent("sj-pages");
        var id = submit(agent, null, crawler("page budget (10) reached",
                fetched("https://jobs.test/a", "# Alpha"),
                blocked("https://jobs.test/b"),
                fetched("https://jobs.test/c", "# Gamma")), NO_TURN);

        var end = awaitEnd(id);
        assertEquals(ScrapeJob.State.SUCCEEDED, end.state());
        assertEquals(3, end.pagesRead());
        assertEquals(2, end.pagesFetched());
        assertEquals(3, end.pagesDiscovered());
        assertEquals("page budget (10) reached", end.stopReason(), "the crawl's own stop reason is kept");

        var rows = pages(id);
        assertEquals(List.of(1, 2, 3), rows.stream().map(PageRow::index).toList());
        assertEquals(List.of(ScrapeJobPage.Outcome.FETCHED, ScrapeJobPage.Outcome.BLOCKED, ScrapeJobPage.Outcome.FETCHED),
                rows.stream().map(PageRow::outcome).toList());
        assertEquals("TURNSTILE", rows.get(1).reason());
        assertNull(rows.get(1).file(), "a page that was not retrieved has no file");
        assertEquals("scrapes/%d/0001.md".formatted(id), rows.get(0).file());
        assertEquals("# Alpha", read(agent, rows.get(0).file()));

        var combined = read(agent, "scrapes/%d/combined.md".formatted(id));
        assertTrue(combined.startsWith("Scraped 3 pages"), combined);
        assertTrue(combined.contains("## https://jobs.test/a\n\n# Alpha"), combined);
        assertTrue(combined.contains("[Not retrieved — TURNSTILE]"), combined);
        assertTrue(combined.contains("# Gamma"), combined);
    }

    @Test
    void aJsonJobWritesOneRecordPerPageAndALineEachInTheCombinedFile() throws Exception {
        var agent = agent("sj-json");
        var id = Tx.run(() -> ScrapeJobService.submitForTest(agent, null,
                ScrapeJobRequest.forOperator(JsonParser.parseString(
                        "{\"url\":\"https://jobs.test/\",\"format\":\"json\"}").getAsJsonObject()),
                false, crawler(null, fetched("https://jobs.test/a", "{\"url\":\"https://jobs.test/a\"}"),
                        blocked("https://jobs.test/b")), NO_TURN).id);

        assertEquals(ScrapeJob.State.SUCCEEDED, awaitEnd(id).state());
        assertEquals("scrapes/%d/0001.json".formatted(id), pages(id).getFirst().file());
        var lines = read(agent, "scrapes/%d/combined.jsonl".formatted(id)).lines().toList();
        assertEquals(2, lines.size(), lines.toString());
        assertEquals("https://jobs.test/b", JsonParser.parseString(lines.get(1)).getAsJsonObject().get("url").getAsString());
        assertEquals("TURNSTILE", JsonParser.parseString(lines.get(1)).getAsJsonObject().get("error").getAsString());
    }

    @Test
    void aJobThatRetrievesNoPageFailsWithTheSeedsReason() {
        var agent = agent("sj-fail");
        var blockedSeed = submit(agent, null, crawler(null, blocked("https://jobs.test/")), NO_TURN);
        var refusedSeed = submit(agent, null, (request, listener, resume) ->
                new WebScrapeTool.JobCrawl("Scraped 0 pages\n", null, "disallowed by robots.txt"), NO_TURN);

        var blockedEnd = awaitEnd(blockedSeed);
        assertEquals(ScrapeJob.State.FAILED, blockedEnd.state());
        assertTrue(blockedEnd.errorMessage().contains("blocked (TURNSTILE)"), blockedEnd.errorMessage());

        var refusedEnd = awaitEnd(refusedSeed);
        assertEquals(ScrapeJob.State.FAILED, refusedEnd.state());
        assertEquals("The starting URL was refused: disallowed by robots.txt.", refusedEnd.errorMessage());
    }

    @Test
    void aCrawlThatThrowsFailsTheJobRatherThanLeavingItRunning() {
        var agent = agent("sj-crash");
        var id = submit(agent, null, (request, listener, resume) -> {
            throw new IllegalStateException("boom");
        }, NO_TURN);

        var end = awaitEnd(id);
        assertEquals(ScrapeJob.State.FAILED, end.state());
        assertEquals("the crawl failed: boom", end.errorMessage());
    }

    // ==================== scheduling ====================

    @Test
    void jobsBeyondTheLimitWaitAndStartOldestFirst() throws Exception {
        var agent = agent("sj-order");
        int limit = Tx.run(WebScrapeSettings::jobMaxConcurrent);
        var blockers = new ArrayList<Blocker>();
        var ids = new ArrayList<Long>();
        for (int i = 0; i < limit + 2; i++) {
            var blocker = new Blocker();
            blockers.add(blocker);
            ids.add(submit(agent, null, "https://jobs.test/order/%d/".formatted(i), blocker, NO_TURN));
        }
        for (int i = 0; i < limit; i++) {
            assertTrue(blockers.get(i).started.await(WAIT.toSeconds(), TimeUnit.SECONDS), "job " + i + " starts");
        }
        assertEquals(ScrapeJob.State.PENDING, state(ids.get(limit)).state(), "every slot is taken");
        assertEquals(ScrapeJob.State.PENDING, state(ids.get(limit + 1)).state());

        // One slot frees: the older of the two waiting jobs takes it, and the newer keeps waiting.
        blockers.getFirst().release.countDown();
        assertTrue(blockers.get(limit).started.await(WAIT.toSeconds(), TimeUnit.SECONDS), "the older waiting job starts");
        assertEquals(ScrapeJob.State.PENDING, state(ids.get(limit + 1)).state(), "the newer one still waits");

        blockers.forEach(b -> b.release.countDown());
        ids.forEach(ScrapeJobServiceTest::awaitEnd);
        assertEquals(0, blockers.getLast().started.getCount(), "the newest job ran once a slot freed");
    }

    // ==================== stopping ====================

    @Test
    void stoppingARunningJobStartsNoFurtherFetchAndKeepsWhatItRead() throws Exception {
        var agent = agent("sj-stop");
        var blocker = new Blocker();
        var id = submit(agent, null, blocker, NO_TURN);
        assertTrue(blocker.started.await(WAIT.toSeconds(), TimeUnit.SECONDS));

        var running = state(id);
        assertEquals(ScrapeJob.State.RUNNING, running.state());
        assertEquals(1, running.pagesRead(), "a page is recorded while the job still runs");
        assertEquals(1, pages(id).size());

        assertEquals(ScrapeJobService.CancelResult.STOPPING, Tx.run(() -> ScrapeJobService.cancel(id)));
        var end = awaitEnd(id);
        assertEquals(ScrapeJob.State.CANCELLED, end.state());
        assertEquals("stopped on request", end.stopReason());
        assertTrue(blocker.stoppedByFlag, "the crawl was stopped by the flag it reads");
        assertFalse(blocker.sawInterrupt, "the job's thread is never interrupted");
        assertEquals(1, pages(id).size());
        assertTrue(read(agent, "scrapes/%d/combined.md".formatted(id)).contains("# One"));
    }

    @Test
    void cancellingAWaitingJobEndsItWithoutRunningIt() throws Exception {
        var agent = agent("sj-cancel-waiting");
        int limit = Tx.run(WebScrapeSettings::jobMaxConcurrent);
        var blockers = new ArrayList<Blocker>();
        var blockerIds = new ArrayList<Long>();
        for (int i = 0; i < limit; i++) {
            var blocker = new Blocker();
            blockers.add(blocker);
            blockerIds.add(submit(agent, null, blocker, NO_TURN));
        }
        for (var blocker : blockers) {
            assertTrue(blocker.started.await(WAIT.toSeconds(), TimeUnit.SECONDS));
        }
        var ran = new AtomicBoolean();
        var waiting = submit(agent, null, (request, listener, resume) -> {
            ran.set(true);
            return new WebScrapeTool.JobCrawl("", null, null);
        }, NO_TURN);
        assertEquals(ScrapeJob.State.PENDING, state(waiting).state());

        assertEquals(ScrapeJobService.CancelResult.CANCELLED, Tx.run(() -> ScrapeJobService.cancel(waiting)));
        blockers.forEach(b -> b.release.countDown());
        blockerIds.forEach(ScrapeJobServiceTest::awaitEnd);
        Tx.run(() -> {
            ScrapeJobService.dispatch();
            return null;
        });

        assertEquals(ScrapeJob.State.CANCELLED, state(waiting).state());
        assertFalse(ran.get(), "a canceled job never runs");
        assertEquals(ScrapeJobService.CancelResult.ALREADY_FINISHED, Tx.run(() -> ScrapeJobService.cancel(waiting)));
    }

    // ==================== pause and resume ====================

    @Test
    void aPausedJobKeepsItsPlaceAndResumingContinuesFromIt() throws Exception {
        var agent = agent("sj-pause");
        var runs = new CopyOnWriteArrayList<CrawlListener.Resume>();
        var turned = new AtomicBoolean();
        var conversationId = conversation(agent, "web", "u-sj-pause");
        var id = Tx.run(() -> ScrapeJobService.submitForTest(agent, conversationId, request("https://jobs.test/"),
                false, resumable(runs), (a, c, notice, owner) -> turned.set(true)).id);
        await(() -> runs.size() == 1 && pagesOf(id) == 1, "the first run reads its first page");

        assertEquals(ScrapeJobService.PauseResult.PAUSING, Tx.run(() -> ScrapeJobService.pause(id)));
        var paused = awaitState(id, ScrapeJob.State.PAUSED);
        assertEquals(1, paused.pagesRead());
        assertEquals("paused", paused.stopReason());
        assertTrue(read(agent, "scrapes/%d/combined.md".formatted(id)).contains("# One"),
                "a paused job's pages so far are combined too");
        assertNotNull(Tx.run(() -> ((ScrapeJobPage) ScrapeJobPage.find("job.id = ?1", id).first()).harvest),
                "what a resume replays is kept while the job can resume");
        Thread.sleep(200);
        assertFalse(turned.get(), "a pause is not an ending: nothing is posted");

        assertEquals(ScrapeJobService.ResumeResult.RESUMED, Tx.run(() -> ScrapeJobService.resume(id)));
        var end = awaitEnd(id);
        assertEquals(ScrapeJob.State.SUCCEEDED, end.state());
        assertEquals(2, end.pagesRead(), "the page read before the pause is not read again");
        assertEquals(List.of(1, 2), pages(id).stream().map(PageRow::index).toList());
        assertTrue(runs.get(1).recorded().containsKey("https://jobs.test/one"), "the resumed run is handed the page it had");
        assertTrue(runs.get(1).timeLeft().compareTo(runs.get(0).timeLeft()) < 0,
                "the time limit counts the time the first run spent");
        await(turned::get, "the ending is posted");
        assertNull(Tx.run(() -> ((ScrapeJobPage) ScrapeJobPage.find("job.id = ?1", id).first()).harvest),
                "an ended job no longer keeps what a resume would replay");
    }

    @Test
    void pausingAWaitingJobKeepsItOutOfTheQueueUntilItIsResumed() throws Exception {
        var agent = agent("sj-pause-waiting");
        int limit = Tx.run(WebScrapeSettings::jobMaxConcurrent);
        var blockers = new ArrayList<Blocker>();
        var blockerIds = new ArrayList<Long>();
        for (int i = 0; i < limit; i++) {
            var blocker = new Blocker();
            blockers.add(blocker);
            blockerIds.add(submit(agent, null, blocker, NO_TURN));
        }
        for (var blocker : blockers) {
            assertTrue(blocker.started.await(WAIT.toSeconds(), TimeUnit.SECONDS));
        }
        var ran = new AtomicBoolean();
        var waiting = submit(agent, null, (request, listener, resume) -> {
            ran.set(true);
            listener.page(fetched("https://jobs.test/w", "# W"));
            return new WebScrapeTool.JobCrawl("", null, null);
        }, NO_TURN);

        assertEquals(ScrapeJobService.PauseResult.PAUSED, Tx.run(() -> ScrapeJobService.pause(waiting)));
        blockers.forEach(b -> b.release.countDown());
        blockerIds.forEach(ScrapeJobServiceTest::awaitEnd);
        Tx.run(() -> {
            ScrapeJobService.dispatch();
            return null;
        });
        assertEquals(ScrapeJob.State.PAUSED, state(waiting).state());
        assertFalse(ran.get(), "a paused job does not start when a slot frees");

        assertEquals(ScrapeJobService.ResumeResult.RESUMED, Tx.run(() -> ScrapeJobService.resume(waiting)));
        assertEquals(ScrapeJob.State.SUCCEEDED, awaitEnd(waiting).state());
    }

    @Test
    void aPausedJobCanBeCancelledOrDeletedAndAnEndedOneNeitherPausesNorResumes() throws Exception {
        var agent = agent("sj-pause-end");
        var first = new Blocker();
        var cancelled = submit(agent, null, first, NO_TURN);
        assertTrue(first.started.await(WAIT.toSeconds(), TimeUnit.SECONDS));
        Tx.run(() -> ScrapeJobService.pause(cancelled));
        awaitState(cancelled, ScrapeJob.State.PAUSED);
        assertEquals(ScrapeJobService.CancelResult.CANCELLED, Tx.run(() -> ScrapeJobService.cancel(cancelled)));
        assertEquals(ScrapeJob.State.CANCELLED, state(cancelled).state());
        assertNull(Tx.run(() -> ((ScrapeJobPage) ScrapeJobPage.find("job.id = ?1", cancelled).first()).harvest));

        var second = new Blocker();
        var deleted = submit(agent, null, second, NO_TURN);
        assertTrue(second.started.await(WAIT.toSeconds(), TimeUnit.SECONDS));
        Tx.run(() -> ScrapeJobService.pause(deleted));
        awaitState(deleted, ScrapeJob.State.PAUSED);
        assertEquals(ScrapeJobService.DeleteResult.DELETED, Tx.run(() -> ScrapeJobService.delete(deleted)));

        assertEquals(ScrapeJobService.PauseResult.NOT_ACTIVE, Tx.run(() -> ScrapeJobService.pause(cancelled)));
        assertEquals(ScrapeJobService.ResumeResult.NOT_PAUSED, Tx.run(() -> ScrapeJobService.resume(cancelled)));
    }

    // ==================== restart ====================

    @Test
    void aJobLeftRunningByAStoppedAppContinuesFromItsPages() throws Exception {
        var agent = agent("sj-restart");
        var runs = new CopyOnWriteArrayList<CrawlListener.Resume>();
        var id = submit(agent, null, resumable(runs), NO_TURN);
        await(() -> runs.size() == 1 && pagesOf(id) == 1, "the first run reads its first page");
        Tx.run(() -> ScrapeJobService.pause(id));
        awaitState(id, ScrapeJob.State.PAUSED);
        // What a stopped app leaves: the row still says RUNNING, and nothing here is running it.
        leftRunning(id, 0);
        var live = new Blocker();
        var liveId = submit(agent, null, live, NO_TURN);
        assertTrue(live.started.await(WAIT.toSeconds(), TimeUnit.SECONDS));

        Tx.run(ScrapeJobService::reconcile);
        Tx.run(() -> {
            ScrapeJobService.dispatch();
            return null;
        });

        assertEquals(ScrapeJob.State.RUNNING, state(liveId).state(), "a job this process is running is left alone");
        var end = awaitEnd(id);
        assertEquals(ScrapeJob.State.SUCCEEDED, end.state());
        assertEquals(2, end.pagesRead(), "it continued rather than starting again");
        assertTrue(runs.get(1).recorded().containsKey("https://jobs.test/one"));
        assertEquals(1, (int) Tx.run(() -> ((ScrapeJob) ScrapeJob.findById(id)).interruptions));
    }

    @Test
    void aJobInterruptedTooOftenWaitsToBeResumed() throws Exception {
        var agent = agent("sj-restart-limit");
        var runs = new CopyOnWriteArrayList<CrawlListener.Resume>();
        var id = submit(agent, null, resumable(runs), NO_TURN);
        await(() -> runs.size() == 1 && pagesOf(id) == 1, "the first run reads its first page");
        Tx.run(() -> ScrapeJobService.pause(id));
        awaitState(id, ScrapeJob.State.PAUSED);
        leftRunning(id, ScrapeJobService.MAX_INTERRUPTIONS - 1);

        Tx.run(ScrapeJobService::reconcile);

        var interrupted = state(id);
        assertEquals(ScrapeJob.State.INTERRUPTED, interrupted.state());
        assertTrue(interrupted.stopReason().startsWith("interrupted 3 times"), interrupted.stopReason());
        assertTrue(read(agent, "scrapes/%d/combined.md".formatted(id)).contains("# One"));
        Thread.sleep(200);
        assertEquals(1, runs.size(), "it is not started on its own");

        assertEquals(ScrapeJobService.ResumeResult.RESUMED, Tx.run(() -> ScrapeJobService.resume(id)));
        var end = awaitEnd(id);
        assertEquals(ScrapeJob.State.SUCCEEDED, end.state());
        assertEquals(2, end.pagesRead());
        assertEquals(0, (int) Tx.run(() -> ((ScrapeJob) ScrapeJob.findById(id)).interruptions),
                "a resume starts the count again");
    }

    @Test
    void aJobRecordsWhereItsCrawlWentOut() {
        var agent = agent("sj-egress");
        var id = submit(agent, null, (request, listener, resume) -> {
            listener.egress("http://74.81.81.81:823");
            listener.page(fetched("https://jobs.test/a", "# Alpha"));
            return new WebScrapeTool.JobCrawl("Scraped 1 page\n", null, null);
        }, NO_TURN);
        awaitEnd(id);

        assertEquals(List.of("http://74.81.81.81:823"),
                Tx.run(() -> ScrapeJob.<ScrapeJob>findById(id).egressRoutes()));
    }

    // ==================== deletion ====================

    @Test
    void deletingAFinishedJobRemovesItsRowsAndItsFolder() {
        var agent = agent("sj-delete");
        var id = submit(agent, null, crawler(null, fetched("https://jobs.test/a", "# Alpha")), NO_TURN);
        awaitEnd(id);
        var folder = AgentService.workspacePath(agent.name).resolve("scrapes/" + id);
        assertTrue(Files.isDirectory(folder));

        assertEquals(ScrapeJobService.DeleteResult.DELETED, Tx.run(() -> ScrapeJobService.delete(id)));
        assertNull(state(id));
        assertEquals(0L, (long) Tx.run(() -> ScrapeJobPage.count("job.id = ?1", id)));
        assertFalse(Files.exists(folder));
    }

    @Test
    void deletingAJobThatHasNotEndedIsRefused() throws Exception {
        var agent = agent("sj-delete-live");
        var blocker = new Blocker();
        var id = submit(agent, null, blocker, NO_TURN);
        assertTrue(blocker.started.await(WAIT.toSeconds(), TimeUnit.SECONDS));

        assertEquals(ScrapeJobService.DeleteResult.NOT_FINISHED, Tx.run(() -> ScrapeJobService.delete(id)));
        assertEquals(ScrapeJob.State.RUNNING, state(id).state());
    }

    @Test
    void deletingTheConversationKeepsTheJobAndDeletingTheAgentRemovesIt() {
        var agent = agent("sj-cascade");
        var conversationId = conversation(agent, "web", "u-sj-cascade");
        var id = submit(agent, conversationId, crawler(null, fetched("https://jobs.test/a", "# Alpha")), NO_TURN);
        awaitEnd(id);

        Tx.run(() -> {
            Message.delete("conversation.id = ?1", conversationId);
            Conversation conversation = Conversation.findById(conversationId);
            conversation.delete();
            return null;
        });
        var kept = state(id);
        assertNotNull(kept, "the results are the agent's, not the chat's");
        assertNull(kept.conversationId());

        Tx.run(() -> {
            AgentService.delete(Agent.findById(agent.id));
            return null;
        });
        assertNull(state(id));
        assertEquals(0L, (long) Tx.run(() -> ScrapeJobPage.count("job.id = ?1", id)));
    }

    // ==================== completion ====================

    @Test
    void aJobFromAConversationPostsItsCompletionAndHandsTheConversationATurn() {
        var agent = agent("sj-complete");
        var conversationId = conversation(agent, "web", "u-sj-complete");
        var turns = new CopyOnWriteArrayList<List<Object>>();
        var id = Tx.run(() -> ScrapeJobService.submitForTest(agent, conversationId, request("https://jobs.test/"),
                true, crawler(null, fetched("https://jobs.test/a", "# Alpha")),
                (a, c, notice, owner) -> turns.add(List.of(a.id, c.id, owner))).id);

        awaitEnd(id);
        await(() -> !turns.isEmpty(), "the completion turn runs");
        assertEquals(List.of(agent.id, conversationId, true), turns.getFirst(),
                "the turn runs in the job's conversation and keeps the asking turn's owner answer");

        var message = Tx.run(() -> {
            Message m = Message.find("conversation.id = ?1 AND messageKind = ?2", conversationId,
                    ScrapeJobService.MESSAGE_KIND_COMPLETE).first();
            return m == null ? null : List.of(m.role, m.content, m.metadata);
        });
        assertNotNull(message);
        assertEquals("user", message.get(0), "USER-role, so the model reads it on the turn that follows");
        assertTrue(message.get(1).startsWith("Background scrape job %d finished".formatted(id)), message.get(1));
        assertEquals(id, JsonParser.parseString(message.get(2)).getAsJsonObject().get("jobId").getAsLong());
    }

    @Test
    void aJobWithNoConversationPostsNothing() throws Exception {
        var agent = agent("sj-silent");
        var turned = new AtomicBoolean();
        var id = submit(agent, null, crawler(null, fetched("https://jobs.test/a", "# Alpha")),
                (a, c, notice, owner) -> turned.set(true));

        awaitEnd(id);
        Thread.sleep(300);
        assertFalse(turned.get());
    }

    @Test
    void theCompletionReplyGoesOutOnATelegramConversationAndWaitsWhenItIsQueued() throws Exception {
        var summary = "Here is the summary.";
        var provider = "sj-model-" + UUID.randomUUID().toString().substring(0, 8);
        var reads = new CopyOnWriteArrayList<String>();
        var llm = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        llm.createContext("/chat/completions", exchange -> {
            reads.add(newestUserLine(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
            LlmReplyFixture.send(exchange, ("{\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\","
                    + "\"content\":\"%s\"},\"finish_reason\":\"stop\"}],"
                    + "\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":5}}").formatted(summary));
        });
        llm.start();
        try {
            registerModel(provider, "http://127.0.0.1:" + llm.getAddress().getPort());
            var agent = agent("sj-telegram", provider, MODEL);
            var token = "sj-tg-" + System.nanoTime();
            var peer = "4242";
            Tx.run(() -> {
                var binding = new TelegramBinding();
                binding.agent = Agent.findById(agent.id);
                binding.botToken = token;
                binding.telegramUserId = peer;
                binding.transport = ChannelTransport.POLLING;
                binding.enabled = true;
                binding.save();
                return null;
            });
            var telegramId = conversation(agent, "telegram", peer);
            var webId = conversation(agent, "web", "u-sj-telegram");

            try (var mock = new MockTelegramServer()) {
                mock.start();
                TelegramChannel.installForTest(token, mock.telegramUrl());
                try {
                    var telegram = jobFinishedIn(telegramId);
                    onFreshThread(() -> wake(agent, telegram));
                    assertEquals(List.of(summary), sentTexts(mock), "the reply goes out on the Telegram chat");

                    long generation = ConversationQueue.tryAcquireOwnership(telegramId,
                            new ConversationQueue.QueuedMessage("held", "telegram", peer, agent), null);
                    assertNotEquals(ConversationQueue.NOT_ACQUIRED, generation,
                            "test precondition: the conversation was free");
                    var queued = jobFinishedIn(telegramId);
                    onFreshThread(() -> wake(agent, queued));
                    assertEquals(List.of(summary), sentTexts(mock),
                            "a queued turn is sent by the queue's drain when it runs, not here");

                    QueueDrainOrchestrator.runOwned(telegramId, generation,
                            ConversationQueue.drain(telegramId, generation));
                    await(() -> !ConversationQueue.isBusy(telegramId), "the drained turn ends");
                    assertEquals(List.of(summary, summary), sentTexts(mock), "the drain sent the queued turn's reply");

                    var web = jobFinishedIn(webId);
                    onFreshThread(() -> wake(agent, web));
                    assertEquals(summary, lastReply(webId), "the web turn ran");
                    assertEquals(List.of(summary, summary), sentTexts(mock),
                            "web chat reads the persisted reply instead");
                    assertEquals(List.of(JOB_FINISHED, JOB_FINISHED, JOB_FINISHED), reads,
                            "each turn reads the completion it was woken for as its newest message");
                } finally {
                    TelegramChannel.clearForTest(token);
                }
            }
        } finally {
            llm.stop(0);
            Tx.run(() -> {
                for (var suffix : new String[] {".baseUrl", ".apiKey", ".models"}) {
                    ConfigService.delete("provider." + provider + suffix);
                }
                return null;
            });
            ProviderRegistry.refresh();
            CircuitBreakers.remove(LlmResilience.breakerName(provider));
        }
    }

    // ==================== helpers ====================

    /** Reads one page, then holds its job RUNNING until the job is stopped or the test releases it. */
    private final class Blocker implements ScrapeJobService.Crawler {
        final CountDownLatch started = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        volatile boolean stoppedByFlag;
        volatile boolean sawInterrupt;

        Blocker() {
            releases.add(release);
        }

        @Override
        public WebScrapeTool.JobCrawl crawl(ScrapeJobRequest request, CrawlListener listener,
                                            CrawlListener.Resume resume) {
            listener.discovered(2);
            if (!resume.recorded().containsKey(request.url() + "one")) {
                listener.page(fetched(request.url() + "one", "# One"));
            }
            started.countDown();
            try {
                while (!listener.stopRequested() && !release.await(20, TimeUnit.MILLISECONDS)) {
                    // held until stopped or released
                }
            } catch (InterruptedException _) {
                sawInterrupt = true;
                Thread.currentThread().interrupt();
            }
            stoppedByFlag = listener.stopRequested();
            if (Thread.currentThread().isInterrupted()) sawInterrupt = true;
            return new WebScrapeTool.JobCrawl("Scraped 1 page\n", null, null);
        }
    }

    /**
     * Reads {@code one}, then holds until it is stopped; handed {@code one} back on a resume, reads
     * {@code two} and finishes. Records what each run was handed.
     */
    private static ScrapeJobService.Crawler resumable(List<CrawlListener.Resume> runs) {
        return (request, listener, resume) -> {
            runs.add(resume);
            listener.discovered(2);
            if (!resume.recorded().containsKey("https://jobs.test/one")) {
                listener.page(fetched("https://jobs.test/one", "# One"));
                long deadline = System.nanoTime() + WAIT.toNanos();
                while (!listener.stopRequested() && System.nanoTime() < deadline) {
                    try {
                        Thread.sleep(20);
                    } catch (InterruptedException _) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
                if (listener.stopRequested()) return new WebScrapeTool.JobCrawl("Scraped 1 page\n", "stopped on request", null);
            }
            listener.page(fetched("https://jobs.test/two", "# Two"));
            return new WebScrapeTool.JobCrawl("Scraped 2 pages\n", null, null);
        };
    }

    /** Put a job's row back to RUNNING, as a stopped app leaves it, having been left so {@code before} times already. */
    private static void leftRunning(Long id, int before) {
        Tx.run(() -> {
            ScrapeJob job = ScrapeJob.findById(id);
            job.state = ScrapeJob.State.RUNNING;
            job.interruptions = before;
            job.save();
            return null;
        });
    }

    private static long pagesOf(Long id) {
        return Tx.run(() -> ScrapeJobPage.count("job.id = ?1", id));
    }

    private static JobState awaitState(Long id, ScrapeJob.State wanted) {
        var now = new AtomicReference<JobState>();
        await(() -> {
            now.set(state(id));
            return now.get() != null && now.get().state() == wanted;
        }, "job " + id + " is " + wanted);
        return now.get();
    }

    private static ScrapeJobService.Crawler crawler(String stoppedBecause, CrawlListener.Page... pages) {
        return (request, listener, resume) -> {
            listener.discovered(pages.length);
            for (var page : pages) listener.page(page);
            return new WebScrapeTool.JobCrawl("Scraped %d pages from %s\n".formatted(pages.length, request.url()),
                    stoppedBecause, null);
        };
    }

    private static CrawlListener.Page fetched(String url, String content) {
        return new CrawlListener.Page(url, url, 0, ScrapeRung.PLAIN, ScrapeReason.OK, content,
                new PageHarvest(url, List.of(URI.create(url + "next")), Map.of(), false));
    }

    private static CrawlListener.Page blocked(String url) {
        return new CrawlListener.Page(url, url, 1, ScrapeRung.PLAIN, ScrapeReason.TURNSTILE, null, null);
    }

    private static ScrapeJobRequest request(String url) {
        return ScrapeJobRequest.forOperator(JsonParser.parseString(
                "{\"url\":\"%s\",\"maxPages\":10,\"maxDepth\":1}".formatted(url)).getAsJsonObject());
    }

    private Agent agent(String prefix) {
        return agent(prefix, "openrouter", "gpt-4.1");
    }

    private Agent agent(String prefix, String provider, String model) {
        var name = prefix + "-" + (System.nanoTime() % 1_000_000_000L);
        var agent = Tx.run(() -> AgentService.create(name, provider, model));
        agents.add(agent);
        return agent;
    }

    /** A stub provider answering at {@code baseUrl}, registered before this returns. */
    private static void registerModel(String provider, String baseUrl) throws InterruptedException {
        Tx.run(() -> {
            ConfigService.set("provider." + provider + ".baseUrl", baseUrl);
            ConfigService.set("provider." + provider + ".apiKey", "sk-test");
            ConfigService.set("provider." + provider + ".models",
                    "[{\"id\":\"" + MODEL + "\",\"name\":\"Scrape reply\",\"contextWindow\":100000,\"maxTokens\":4096}]");
            return null;
        });
        // refresh() returns at once while another thread's refresh runs, and that one may predate this commit.
        for (var i = 0; i < 50 && ProviderRegistry.get(provider) == null; i++) {
            ProviderRegistry.refresh();
            if (ProviderRegistry.get(provider) == null) Thread.sleep(20);
        }
        assertNotNull(ProviderRegistry.get(provider), "test precondition: the stub provider must register");
    }

    /** A finished job's completion row, which the resumed turn answers; returns the conversation. */
    /** A scrape job's completion notice, posted in {@code conversationId} as {@link ScrapeJobService} posts one. */
    private record Finished(Conversation conversation, Long notice) {}

    private static Finished jobFinishedIn(Long conversationId) {
        return Tx.run(() -> {
            Conversation conversation = Conversation.findById(conversationId);
            var notice = BackgroundCompletion.post(conversation, JOB_FINISHED, ScrapeJobService.MESSAGE_KIND_COMPLETE,
                    "{}");
            return new Finished(conversation, notice.id);
        });
    }

    /** What {@link ScrapeJobService}'s completion turn does once the notice commits. */
    private static void wake(Agent agent, Finished finished) {
        BackgroundCompletion.wake(agent, finished.conversation(), finished.notice(), true);
    }

    /** The newest user message a request carries, the clock line every turn adds aside. */
    private static String newestUserLine(String body) {
        var messages = JsonParser.parseString(body).getAsJsonObject().getAsJsonArray("messages");
        for (int i = messages.size() - 1; i >= 0; i--) {
            var message = messages.get(i).getAsJsonObject();
            if (!"user".equals(message.get("role").getAsString())) continue;
            var content = message.get("content").getAsString();
            if (!content.contains(CurrentTimeInjector.HEADING)) return content;
        }
        return "";
    }

    private static String lastReply(Long conversationId) {
        return Tx.run(() -> {
            Message reply = Message.find("conversation.id = ?1 AND role = ?2 ORDER BY id DESC", conversationId,
                    MessageRole.ASSISTANT.value).first();
            return reply == null ? null : reply.content;
        });
    }

    private static List<String> sentTexts(MockTelegramServer telegram) {
        return telegram.requests().stream()
                .filter(r -> r.method().equalsIgnoreCase("sendMessage"))
                .map(r -> JsonParser.parseString(r.body()).getAsJsonObject().get("text").getAsString())
                .toList();
    }

    private static void onFreshThread(Runnable body) throws InterruptedException {
        var error = new AtomicReference<Throwable>();
        var thread = Thread.ofVirtual().start(() -> {
            try {
                body.run();
            } catch (Throwable t) {
                error.set(t);
            }
        });
        thread.join(WAIT.toMillis());
        assertFalse(thread.isAlive(), "the turn ends within " + WAIT);
        if (error.get() != null) throw new AssertionError(error.get());
    }

    private static Long conversation(Agent agent, String channel, String peer) {
        return Tx.run(() -> ConversationService.create(Agent.findById(agent.id), channel, peer).id);
    }

    private static Long submit(Agent agent, Long conversationId, ScrapeJobService.Crawler crawler,
                               ScrapeJobService.CompletionTurn turn) {
        return submit(agent, conversationId, "https://jobs.test/", crawler, turn);
    }

    private static Long submit(Agent agent, Long conversationId, String url, ScrapeJobService.Crawler crawler,
                               ScrapeJobService.CompletionTurn turn) {
        return Tx.run(() -> ScrapeJobService.submitForTest(agent, conversationId, request(url), false, crawler, turn).id);
    }

    private record JobState(ScrapeJob.State state, int pagesRead, int pagesFetched, int pagesDiscovered,
                            String stopReason, String errorMessage, Long conversationId) {}

    private record PageRow(int index, ScrapeJobPage.Outcome outcome, String reason, String file) {}

    private static JobState state(Long id) {
        return Tx.run(() -> {
            ScrapeJob job = ScrapeJob.findById(id);
            return job == null ? null : new JobState(job.state, job.pagesRead, job.pagesFetched, job.pagesDiscovered,
                    job.stopReason, job.errorMessage, job.conversation == null ? null : job.conversation.id);
        });
    }

    private static List<PageRow> pages(Long id) {
        return Tx.run(() -> {
            List<ScrapeJobPage> rows = ScrapeJobPage.find("job.id = ?1 ORDER BY pageIndex", id).fetch();
            return rows.stream().map(p -> new PageRow(p.pageIndex, p.outcome, p.reason, p.file)).toList();
        });
    }

    private static JobState awaitEnd(Long id) {
        var end = new AtomicReference<JobState>();
        await(() -> {
            var now = state(id);
            end.set(now);
            return now != null && now.state().terminal();
        }, "job " + id + " ends");
        return end.get();
    }

    private static void await(BooleanSupplier condition, String what) {
        long deadline = System.nanoTime() + WAIT.toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) fail("timed out waiting until " + what);
            try {
                Thread.sleep(25);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        }
    }

    private static String read(Agent agent, String path) throws IOException {
        return Files.readString(AgentService.workspacePath(agent.name).resolve(path));
    }

    private static void deleteTree(Path dir) throws IOException {
        if (!Files.exists(dir)) return;
        try (var walk = Files.walk(dir)) {
            for (var path : walk.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
        }
    }
}
