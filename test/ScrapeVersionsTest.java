import jakarta.persistence.PersistenceException;
import models.Agent;
import models.Message;
import models.ScrapeJob;
import models.ScrapeJobPage;
import models.ScrapeJobVersion;
import org.junit.jupiter.api.Test;
import services.AgentService;
import services.EventLogger;
import services.Tx;
import services.scrape.ScrapeJobService;
import services.scrape.ScrapeJobService.AgainResult;
import services.scrape.ScrapeJobService.Answer;
import services.scrape.ScrapeVersions;
import services.scrape.ScrapeVersions.DeleteResult;
import services.scrape.ScrapeVersions.MoveResult;
import tools.scrape.CrawlListener;
import tools.scrape.WebScrapeSettings;
import utils.UniqueViolations;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

/**
 * Running a scrape again and its versions (JF-1829), through {@link ScrapeJobService} with crawlers that fetch nothing.
 * Every row belongs to an agent the test creates, and every read is of what has been committed.
 */
class ScrapeVersionsTest extends ScrapeJobUnitTest {

    private static final String SITE = "https://jobs.test/";

    // ==================== run again ====================

    @Test
    void aScrapeThatFinishedFailedOrWasStoppedRunsAgainFromNothingAsItsNextVersion() throws Exception {
        var agent = agent("sv-again");
        var finished = submit(agent, null, reads("First"), NO_TURN);
        var failed = submit(agent, null, readsThenFails("First"), NO_TURN);
        var blocker = new Blocker();
        var stopped = submit(agent, null, blocker, NO_TURN);
        assertTrue(blocker.started.await(WAIT.toSeconds(), TimeUnit.SECONDS));
        Tx.run(() -> ScrapeJobService.cancel(stopped));

        var before = List.of(ScrapeJob.State.SUCCEEDED, ScrapeJob.State.FAILED, ScrapeJob.State.CANCELLED);
        var ids = List.of(finished, failed, stopped);
        for (int i = 0; i < ids.size(); i++) {
            var id = ids.get(i);
            assertEquals(before.get(i), awaitEnd(id).state());
            var firstPages = pageFiles(id, 1);
            var resumes = new CopyOnWriteArrayList<CrawlListener.Resume>();

            assertEquals(AgainResult.QUEUED, runAgain(id, (request, listener, resume) -> {
                resumes.add(resume);
                return reads("Second").crawl(request, listener, resume);
            }));

            assertEquals(ScrapeJob.State.SUCCEEDED, awaitEnd(id).state());
            assertEquals(List.of("2 SUCCEEDED", "1 " + before.get(i)), versions(id));
            assertTrue(resumes.getFirst().recorded().isEmpty(), "no page of an earlier run is replayed");
            assertEquals(List.of("scrapes/%d/v2/0001.md".formatted(id)), pageFiles(id, 2));
            assertEquals("# Second", read(agent, pageFiles(id, 2).getFirst()));
            assertTrue(read(agent, "scrapes/%d/v2/combined.md".formatted(id)).contains("# Second"));
            assertEquals(firstPages, pageFiles(id, 1), "the version before keeps its page records");
            assertNotEquals("# Second", read(agent, firstPages.getFirst()), "and its files");
        }
    }

    @Test
    void runAgainStartsTheCountsOverAndKeepsThoseOfTheVersionBefore() {
        var agent = agent("sv-counts");
        var id = submit(agent, null, crawler("page budget (10) reached", fetched(SITE + "a", "# A"),
                fetched(SITE + "b", "# B"), blocked(SITE + "c")), NO_TURN);
        awaitEnd(id);
        runAgain(id, reads("Second"));
        awaitEnd(id);

        var job = state(id);
        assertEquals(List.of(1, 1, 1), List.of(job.pagesRead(), job.pagesFetched(), job.pagesDiscovered()));
        assertNull(job.stopReason());
        ScrapeJobVersion first = Tx.run(() -> ScrapeVersions.numbered(id, 1));
        assertEquals(List.of(3, 2, 3), List.of(first.pagesRead, first.pagesFetched, first.pagesDiscovered));
        assertEquals("page budget (10) reached", first.stopReason);
    }

    @Test
    void aRunAgainHasItsWholeTimeLimitAndNothingOfTheRunBeforeOrOfWhoAskedForIt() {
        var agent = agent("sv-afresh");
        var chat = conversation(agent, "web", "u-sv-afresh");
        var id = Tx.run(() -> ScrapeJobService.submitForTest(agent, chat, request(SITE), true, reads("First"), NO_TURN).id);
        awaitEnd(id);
        Tx.run(() -> {
            ScrapeJob job = ScrapeJob.findById(id);
            job.runtimeMillis = Duration.ofDays(1).toMillis();
            job.interruptions = 2;
            job.recordEgress(null);
            job.save();
        });
        var resumes = new CopyOnWriteArrayList<CrawlListener.Resume>();

        assertEquals(AgainResult.QUEUED, runAgain(id, (request, listener, resume) -> {
            resumes.add(resume);
            return reads("Second").crawl(request, listener, resume);
        }));
        awaitEnd(id);

        assertEquals(Duration.ofMinutes(request(SITE).maxMinutes()), resumes.getFirst().timeLeft());
        ScrapeJob job = Tx.run(() -> ScrapeJob.findById(id));
        assertNull(job.conversation, "nobody in a chat asked for this run");
        assertFalse(job.ownerInitiated);
        assertNull(job.egress);
        assertEquals(0, job.interruptions);
    }

    @Test
    void aScrapeAnUpgradeGaveNoVersionKeepsItsPagesAsOneWhenItRunsAgain() throws Exception {
        var agent = agent("sv-unupgraded");
        var id = submit(agent, null, SITE, reads("First"), NO_TURN);
        awaitEnd(id);
        Tx.run(() -> ScrapeJobVersion.delete("job.id = ?1", id));

        runAgain(id, reads("Second"));
        awaitEnd(id);

        assertEquals(List.of("2 SUCCEEDED", "1 SUCCEEDED"), versions(id));
        assertEquals("# First", read(agent, pageFiles(id, 1).getFirst()));
    }

    @Test
    void waitingScrapesStartInTheOrderTheyWereAskedForWhateverTheirAge() throws Exception {
        var agent = agent("sv-queue");
        var old = submit(agent, null, SITE + "old", reads("First"), NO_TURN);
        awaitEnd(old);
        var running = IntStream.range(0, Tx.run(WebScrapeSettings::jobMaxConcurrent)).mapToObj(_ -> new Blocker()).toList();
        for (var blocker : running) {
            submit(agent, null, blocker, NO_TURN);
            assertTrue(blocker.started.await(WAIT.toSeconds(), TimeUnit.SECONDS));
        }
        var newer = new Blocker();
        submit(agent, null, newer, NO_TURN);
        var again = new Blocker();
        runAgain(old, again);

        running.getFirst().release.countDown();

        assertTrue(newer.started.await(WAIT.toSeconds(), TimeUnit.SECONDS), "the one asked for first takes the free slot");
        assertEquals(ScrapeJob.State.PENDING, state(old).state(), "the one asked for again waits its turn");
        newer.release.countDown();
        assertTrue(again.started.await(WAIT.toSeconds(), TimeUnit.SECONDS));
    }

    @Test
    void aScrapeThatHasNotEndedIsNotRunAgain() throws Exception {
        var agent = agent("sv-live");
        var blocker = new Blocker();
        var id = submit(agent, null, blocker, NO_TURN);
        assertTrue(blocker.started.await(WAIT.toSeconds(), TimeUnit.SECONDS));

        assertEquals(AgainResult.NOT_ENDED, runAgain(id, reads("Second")));
        Tx.run(() -> ScrapeJobService.pause(id));
        awaitState(id, ScrapeJob.State.PAUSED);
        assertEquals(AgainResult.NOT_ENDED, runAgain(id, reads("Second")));
        assertEquals(1, runNumber(id));
        assertEquals(AgainResult.NOT_FOUND, runAgain(Long.MAX_VALUE, reads("Second")));
    }

    @Test
    void anotherAddressIsNotARunOfThisScrape() {
        var agent = agent("sv-other");
        var id = submit(agent, null, SITE, reads("First"), NO_TURN);
        awaitEnd(id);

        var second = reads("Second");
        assertThrows(IllegalArgumentException.class, () -> runAgain(id, SITE + "other", second));
        assertEquals(1, runNumber(id));
        assertEquals(ScrapeJob.State.SUCCEEDED, state(id).state());

        assertEquals(AgainResult.QUEUED, runAgain(id, "http://www.JOBS.test", reads("Second")));
        awaitEnd(id);
        assertEquals("http://www.JOBS.test", Tx.run(() -> ScrapeJob.<ScrapeJob>findById(id).url));
    }

    // ==================== which version is the latest ====================

    @Test
    void theLatestStaysWhileARunGoesOnAndTheFinishedRunTakesItsPlace() throws Exception {
        var agent = agent("sv-latest");
        var id = submit(agent, null, reads("First"), NO_TURN);
        awaitEnd(id);
        var blocker = new Blocker();
        runAgain(id, blocker);
        assertTrue(blocker.started.await(WAIT.toSeconds(), TimeUnit.SECONDS));

        assertEquals(1, latest(id));
        assertEquals("# First", read(agent, pageFiles(id, 1).getFirst()));

        blocker.release.countDown();
        awaitEnd(id);
        assertEquals(2, latest(id));
    }

    @Test
    void aRunThatFailsOrIsStoppedGoesBelowTheLatestAndOneThatFinishesOnTop() throws Exception {
        var agent = agent("sv-below");
        var id = submit(agent, null, reads("First"), NO_TURN);
        awaitEnd(id);
        runAgain(id, readsThenFails("Second"));
        awaitEnd(id);
        assertEquals(List.of("1 SUCCEEDED", "2 FAILED"), versions(id));

        var blocker = new Blocker();
        runAgain(id, blocker);
        assertTrue(blocker.started.await(WAIT.toSeconds(), TimeUnit.SECONDS));
        Tx.run(() -> ScrapeJobService.cancel(id));
        awaitEnd(id);
        assertEquals(List.of("1 SUCCEEDED", "3 CANCELLED", "2 FAILED"), versions(id));

        runAgain(id, reads("Fourth"));
        awaitEnd(id);
        assertEquals(List.of("4 SUCCEEDED", "1 SUCCEEDED", "3 CANCELLED", "2 FAILED"), versions(id));
    }

    @Test
    void aRunThatReadNoPageLeavesNoVersionAndSaysWhyUntilTheNextRun() {
        var agent = agent("sv-nothing");
        var id = submit(agent, null, reads("First"), NO_TURN);
        awaitEnd(id);
        runAgain(id, crawler(null, blocked(SITE)));

        var end = awaitEnd(id);
        assertEquals(ScrapeJob.State.FAILED, end.state());
        assertEquals("No page could be read: the starting page was blocked (TURNSTILE).", end.errorMessage());
        assertEquals(List.of("1 SUCCEEDED"), versions(id));
        assertEquals(1L, pageCount(id, 2), "the page it could not read is still listed");

        runAgain(id, reads("Third"));
        awaitEnd(id);
        assertEquals(List.of("3 SUCCEEDED", "1 SUCCEEDED"), versions(id));
        assertEquals(0L, pageCount(id, 2));
        assertFalse(Files.exists(folder(agent, "scrapes/%d/v2".formatted(id))));
    }

    @Test
    void stoppingAPausedRunKeepsWhatItReadAsAVersionBelowTheLatest() {
        var agent = agent("sv-stop-paused");
        var id = submit(agent, null, SITE, reads("First"), NO_TURN);
        awaitEnd(id);
        var runs = new CopyOnWriteArrayList<CrawlListener.Resume>();
        runAgain(id, resumable(runs));
        await(() -> pageCount(id, 2) == 1, "the second run reads its first page");
        Tx.run(() -> ScrapeJobService.pause(id));
        awaitState(id, ScrapeJob.State.PAUSED);
        assertEquals(List.of("1 SUCCEEDED"), versions(id), "a paused run is no version yet");

        assertEquals(ScrapeJobService.CancelResult.CANCELLED, Tx.run(() -> ScrapeJobService.cancel(id)));

        assertEquals(List.of("1 SUCCEEDED", "2 CANCELLED"), versions(id));
        assertEquals(1L, pageCount(id, 2));
    }

    // ==================== pause, resume and restart ====================

    @Test
    void pausingAndResumingARunContinuesItsVersionAndLeavesTheOthersAlone() throws Exception {
        var agent = agent("sv-pause");
        var id = submit(agent, null, SITE, reads("First"), NO_TURN);
        awaitEnd(id);
        var runs = new CopyOnWriteArrayList<CrawlListener.Resume>();
        runAgain(id, resumable(runs));
        await(() -> runs.size() == 1 && pageCount(id, 2) == 1, "the second run reads its first page");
        Tx.run(() -> ScrapeJobService.pause(id));
        awaitState(id, ScrapeJob.State.PAUSED);
        assertEquals(1, latest(id));

        Tx.run(() -> ScrapeJobService.resume(id));
        awaitEnd(id);

        assertContinuedAsVersionTwo(agent, id, runs);
    }

    @Test
    void aRestartInTheMiddleOfARunContinuesItsVersionAndLeavesTheOthersAlone() throws Exception {
        var agent = agent("sv-restart");
        var id = submit(agent, null, SITE, reads("First"), NO_TURN);
        awaitEnd(id);
        var runs = new CopyOnWriteArrayList<CrawlListener.Resume>();
        runAgain(id, resumable(runs));
        await(() -> runs.size() == 1 && pageCount(id, 2) == 1, "the second run reads its first page");
        Tx.run(() -> ScrapeJobService.pause(id));
        awaitState(id, ScrapeJob.State.PAUSED);
        leftRunning(id, 0);

        Tx.run(ScrapeJobService::reconcile);
        Tx.run(() -> {
            ScrapeJobService.dispatch();
            return null;
        });
        awaitEnd(id);

        assertContinuedAsVersionTwo(agent, id, runs);
    }

    private static void assertContinuedAsVersionTwo(Agent agent, Long id, List<CrawlListener.Resume> runs)
            throws IOException {
        assertEquals(List.of("2 SUCCEEDED", "1 SUCCEEDED"), versions(id));
        assertEquals(List.of("https://jobs.test/one"), List.copyOf(runs.get(1).recorded().keySet()),
                "it is handed this run's page, and none of the version before");
        assertEquals(List.of("scrapes/%d/v2/0001.md".formatted(id), "scrapes/%d/v2/0002.md".formatted(id)),
                pageFiles(id, 2));
        assertEquals(List.of("scrapes/%d/v1/0001.md".formatted(id)), pageFiles(id, 1));
        assertEquals("# First", read(agent, pageFiles(id, 1).getFirst()));
    }

    // ==================== order ====================

    @Test
    void movingAVersionToTheTopMakesItTheLatest() {
        var id = withVersions(agent("sv-move"), 3);
        assertEquals(List.of("3 SUCCEEDED", "2 SUCCEEDED", "1 SUCCEEDED"), versions(id));

        var events = EventLogger.captureMatchingForTest(e -> e.message().startsWith("Scrape job %d: ".formatted(id)),
                _ -> assertEquals(MoveResult.MOVED, move(id, 1, 0, 3, 2, 1)));

        assertEquals(List.of("1 SUCCEEDED", "3 SUCCEEDED", "2 SUCCEEDED"), versions(id));
        assertEquals(1, latest(id));
        assertEquals(List.of("Scrape job %d: version 1 is the latest".formatted(id)),
                events.stream().map(EventLogger.Captured::message).toList());
    }

    @Test
    void movingAVersionBelowTheLatestChangesOnlyTheOrder() {
        var id = withVersions(agent("sv-move-below"), 3);

        var events = EventLogger.captureMatchingForTest(e -> e.message().startsWith("Scrape job %d: ".formatted(id)),
                _ -> assertEquals(MoveResult.MOVED, move(id, 2, 2, 3, 2, 1)));

        assertEquals(List.of("3 SUCCEEDED", "1 SUCCEEDED", "2 SUCCEEDED"), versions(id));
        assertEquals(List.of(), events, "the latest is the one it was");
    }

    @Test
    void aMoveAgainstAnotherOrderOrOutsideTheListMovesNothing() {
        var id = withVersions(agent("sv-move-stale"), 2);

        assertEquals(MoveResult.ORDER_CHANGED, move(id, 1, 0, 1, 2));
        assertEquals(MoveResult.ORDER_CHANGED, move(id, 1, 0, 1));
        assertEquals(MoveResult.GONE, move(id, 3, 0, 2, 1));
        assertEquals(MoveResult.GONE, move(Long.MAX_VALUE, 1, 0, 2, 1));
        assertThrows(IllegalArgumentException.class, () -> move(id, 1, 2, 2, 1));
        assertThrows(IllegalArgumentException.class, () -> move(id, 1, -1, 2, 1));
        assertEquals(List.of("2 SUCCEEDED", "1 SUCCEEDED"), versions(id));
    }

    @Test
    void aMoveWaitsForTheRunThatEndsAndIsRefusedForTheVersionItAdded() {
        var agent = agent("sv-move-race");
        var id = withVersions(agent, 2);

        var moved = RaceFixture.whileSaving(() -> {
            ScrapeJob job = ScrapeJob.findById(id);
            job.runNumber = 3;
            job.save();
            var third = ScrapeJobVersion.ofLastRun(job);
            third.place = 2;
            third.save();
        }, () -> move(id, 1, 0, 2, 1));

        assertEquals(MoveResult.ORDER_CHANGED, moved);
        assertEquals(List.of("2 SUCCEEDED", "1 SUCCEEDED", "3 SUCCEEDED"), versions(id));
    }

    // ==================== deleting ====================

    @Test
    void deletingAVersionRemovesItsPagesAndFilesAndNoOthers() throws Exception {
        var agent = agent("sv-delete");
        var id = withVersions(agent, 3);

        assertEquals(DeleteResult.DELETED, Tx.run(() -> ScrapeVersions.delete(id, 2)));

        assertEquals(List.of("3 SUCCEEDED", "1 SUCCEEDED"), versions(id));
        assertEquals(List.of(1L, 0L, 1L), List.of(pageCount(id, 1), pageCount(id, 2), pageCount(id, 3)));
        assertFalse(Files.exists(folder(agent, "scrapes/%d/v2".formatted(id))));
        assertEquals("# Run 1", read(agent, "scrapes/%d/v1/0001.md".formatted(id)));
        assertEquals("# Run 3", read(agent, "scrapes/%d/v3/0001.md".formatted(id)));
        assertEquals(DeleteResult.GONE, Tx.run(() -> ScrapeVersions.delete(id, 2)));
        assertEquals(DeleteResult.GONE, Tx.run(() -> ScrapeVersions.delete(Long.MAX_VALUE, 1)));
    }

    @Test
    void deletingTheLatestMakesTheNextOneTheLatestAndTheOnlyOneLeftStays() {
        var agent = agent("sv-delete-latest");
        var id = withVersions(agent, 2);

        assertEquals(DeleteResult.DELETED, Tx.run(() -> ScrapeVersions.delete(id, 2)));
        assertEquals(1, latest(id));
        assertEquals(DeleteResult.ONLY_ONE, Tx.run(() -> ScrapeVersions.delete(id, 1)));
        assertEquals(List.of("1 SUCCEEDED"), versions(id));
        assertEquals(1L, pageCount(id, 1));

        runAgain(id, reads("Third"));
        awaitEnd(id);
        assertEquals(List.of("3 SUCCEEDED", "1 SUCCEEDED"), versions(id), "a deleted version's number is not given again");
    }

    @Test
    void deletingAVersionWhileAnotherRunGoesOnLeavesThatRunAlone() throws Exception {
        var agent = agent("sv-delete-live");
        var id = withVersions(agent, 2);
        var blocker = new Blocker();
        runAgain(id, blocker);
        assertTrue(blocker.started.await(WAIT.toSeconds(), TimeUnit.SECONDS));

        assertEquals(DeleteResult.DELETED, Tx.run(() -> ScrapeVersions.delete(id, 2)));
        assertEquals(DeleteResult.GONE, Tx.run(() -> ScrapeVersions.delete(id, 3)), "it is no version yet");
        blocker.release.countDown();
        awaitEnd(id);

        assertEquals(List.of("3 SUCCEEDED", "1 SUCCEEDED"), versions(id));
        assertEquals("# One", read(agent, "scrapes/%d/v3/0001.md".formatted(id)));
    }

    @Test
    void deletingAVersionFromBeforeVersionsKeepsTheFoldersInsideItsOwn() throws Exception {
        var agent = agent("sv-delete-legacy");
        var id = withVersions(agent, 2);
        var root = folder(agent, "scrapes/" + id);
        Files.writeString(root.resolve("0001.md"), "# Old");
        Files.writeString(root.resolve("combined.md"), "# Old");
        Tx.run(() -> {
            var first = ScrapeVersions.numbered(id, 1);
            first.folder = "scrapes/" + id;
            first.save();
        });

        assertEquals(DeleteResult.DELETED, Tx.run(() -> ScrapeVersions.delete(id, 1)));

        assertFalse(Files.exists(root.resolve("0001.md")));
        assertFalse(Files.exists(root.resolve("combined.md")));
        assertEquals("# Run 2", read(agent, "scrapes/%d/v2/0001.md".formatted(id)));
    }

    @Test
    void deletingTheScrapeRemovesEveryVersionAndFreesItsAddress() throws Exception {
        var agent = agent("sv-delete-all");
        var id = withVersions(agent, 2);
        var elsewhere = folder(agent, "scrapes/taken-from-another");
        Files.createDirectories(elsewhere);
        Files.writeString(elsewhere.resolve("0001.md"), "# Old");
        Tx.run(() -> {
            var first = ScrapeVersions.numbered(id, 1);
            first.folder = "scrapes/taken-from-another";
            first.save();
        });

        var events = EventLogger.captureMatchingForTest(e -> e.message().startsWith("Scrape job %d: ".formatted(id)),
                _ -> assertEquals(ScrapeJobService.DeleteResult.DELETED, Tx.run(() -> ScrapeJobService.delete(id))));

        assertEquals(List.of("Scrape job %d: it has no version any more".formatted(id)),
                events.stream().map(EventLogger.Captured::message).toList());
        assertEquals(List.of(0L, 0L), Tx.run(() -> List.of(ScrapeJobVersion.count("job.id = ?1", id),
                ScrapeJobPage.count("job.id = ?1", id))));
        assertFalse(Files.exists(folder(agent, "scrapes/" + id)));
        assertFalse(Files.exists(elsewhere));
        var next = submit(agent, null, SITE, reads("New"), NO_TURN);
        awaitEnd(next);
        assertEquals(List.of("1 SUCCEEDED"), versions(next));
    }

    // ==================== one scrape of an address ====================

    @Test
    void theDatabaseRefusesASecondRowForOneAgentAndAddress() {
        var agent = agent("sv-unique");
        awaitEnd(submit(agent, null, SITE, reads("First"), NO_TURN));

        var refused = assertThrows(PersistenceException.class, () -> Tx.run(() -> row(agent, "http://www.JOBS.test")));

        assertTrue(UniqueViolations.causedBy(refused), refused.toString());
        assertEquals(1L, scrapesOf(agent));
        Tx.run(() -> row(agent, SITE + "other"));
        Tx.run(() -> row(agent, SITE + "?q=1"));
        assertEquals(3L, scrapesOf(agent));
        var another = agent("sv-unique-other");
        Tx.run(() -> row(another, SITE));
        assertEquals(1L, scrapesOf(another));
    }

    @Test
    void twoStartsAtTheSameMomentLeaveOneScrapeAndBothNameIt() throws Exception {
        var agent = agent("sv-race");
        record Starts(Long first, CompletableFuture<ScrapeJobService.Submission> second) {}
        var starts = SeparateTx.run(() -> {
            var first = ScrapeJobService.submitForTest(agent, null, request(SITE), false, reads("First"), NO_TURN);
            var second = RaceFixture.fork(() -> ScrapeJobService.submit(agent, null, request("http://www.jobs.test"), false));
            RaceFixture.awaitInsertRunningInto("scrape_job");
            return new Starts(first.id, second);
        });

        var second = starts.second().get(WAIT.toSeconds(), TimeUnit.SECONDS);

        assertFalse(second.created());
        assertEquals(starts.first(), second.job().id);
        awaitEnd(starts.first());
        assertEquals(1L, scrapesOf(agent));
    }

    @Test
    void askingForAnAddressWhoseScrapeHasNotEndedStartsNothing() throws Exception {
        var agent = agent("sv-ask");
        var chat = conversation(agent, "web", "u-sv-ask");
        var blocker = new Blocker();
        var id = submit(agent, chat, blocker, NO_TURN);
        assertTrue(blocker.started.await(WAIT.toSeconds(), TimeUnit.SECONDS));
        var url = Tx.run(() -> ScrapeJob.<ScrapeJob>findById(id).url);

        assertPointedTo(agent, url, id, chat, ScrapeJob.State.RUNNING);
        Tx.run(() -> ScrapeJobService.pause(id));
        awaitState(id, ScrapeJob.State.PAUSED);
        assertPointedTo(agent, url, id, chat, ScrapeJob.State.PAUSED);
        for (var state : List.of(ScrapeJob.State.PENDING, ScrapeJob.State.INTERRUPTED)) {
            var waiting = Tx.run(() -> {
                var row = row(agent, SITE + state);
                // Nothing dispatches it: only a commit that queued a job does, and the runner skips test mode.
                row.state = state;
                return row.<ScrapeJob>save().id;
            });
            assertPointedTo(agent, SITE + state, waiting, null, state);
            Tx.run(() -> ScrapeJob.<ScrapeJob>findById(waiting).delete());
        }
        assertEquals(1L, scrapesOf(agent));
    }

    private static void assertPointedTo(Agent agent, String url, Long id, Long toldChat, ScrapeJob.State state) {
        var asked = ScrapeJobService.ask(agent, null, request(url), true, false);
        assertEquals(Answer.NOT_ENDED, asked.answer());
        assertEquals(id, asked.job().id);
        assertEquals(toldChat, asked.conversation());
        assertEquals(state, state(id).state());
        assertEquals(1, runNumber(id));
    }

    @Test
    void aGuestDoesNotRunTheOwnersScrapeAgain() {
        var agent = agent("sv-guest");
        var owners = conversation(agent, "telegram", "sv-owner");
        var guests = conversation(agent, "telegram", "sv-guest");
        var byForm = submit(agent, null, SITE + "form", reads("First"), NO_TURN);
        var byOwner = Tx.run(() -> ScrapeJobService.submitForTest(agent, guests, request(SITE + "owner"), true,
                reads("First"), NO_TURN).id);
        var byAnotherGuest = submit(agent, owners, SITE + "another", reads("First"), NO_TURN);
        for (var id : List.of(byForm, byOwner, byAnotherGuest)) awaitEnd(id);

        for (var url : List.of(SITE + "form", SITE + "owner", SITE + "another")) {
            assertEquals(Answer.NOT_THEIRS, ScrapeJobService.ask(agent, guests, request(url), false, true).answer(), url);
        }
        for (var id : List.of(byForm, byOwner, byAnotherGuest)) {
            assertEquals(List.of("1 SUCCEEDED"), versions(id));
            assertEquals(1, runNumber(id));
        }
    }

    // ==================== what the chat is told ====================

    @Test
    void theCompletionOfARunAgainSaysWhichVersionIsTheLatest() {
        var agent = agent("sv-told");
        var chat = conversation(agent, "web", "u-sv-told");
        var id = submit(agent, chat, SITE, reads("First"), NO_TURN);
        awaitTold(chat, 1);
        Tx.run(() -> ScrapeJobService.runAgainForTest(id, chat, request(SITE), false, reads("Second"), NO_TURN));
        awaitTold(chat, 2);
        Tx.run(() -> ScrapeJobService.runAgainForTest(id, chat, request(SITE), false, readsThenFails("Third"), NO_TURN));

        var told = awaitTold(chat, 3);
        assertEquals("""
                Background scrape job %1$d finished: 1 of 1 pages retrieved from https://jobs.test/. Its pages are in \
                the workspace folder 'scrapes/%1$d/v1', combined in 'scrapes/%1$d/v1/combined.md'.

                Scraped 1 pages from https://jobs.test/""".formatted(id), told.get(0));
        assertEquals("""
                Background scrape job %1$d finished: 1 of 1 pages retrieved from https://jobs.test/. Its pages are in \
                the workspace folder 'scrapes/%1$d/v2', combined in 'scrapes/%1$d/v2/combined.md'.

                This is version 2 of the scrape, and now its latest.

                Scraped 1 pages from https://jobs.test/""".formatted(id), told.get(1));
        assertEquals("""
                Background scrape job %1$d for https://jobs.test/ failed: the crawl failed: boom

                Version 2 is still the scrape's latest, in the workspace folder 'scrapes/%1$d/v2'.""".formatted(id), told.get(2));
    }

    // ==================== helpers ====================

    private static ScrapeJobService.Crawler reads(String heading) {
        return crawler(null, fetched(SITE + "page", "# " + heading));
    }

    private static ScrapeJobService.Crawler readsThenFails(String heading) {
        return (_, listener, _) -> {
            listener.discovered(1);
            listener.page(fetched(SITE + "page", "# " + heading));
            throw new IllegalStateException("boom");
        };
    }

    /** A scrape run {@code count} times, each run finished with a page of its own. */
    private Long withVersions(Agent agent, int count) {
        var id = submit(agent, null, SITE, reads("Run 1"), NO_TURN);
        awaitEnd(id);
        IntStream.rangeClosed(2, count).forEach(run -> {
            assertEquals(AgainResult.QUEUED, runAgain(id, reads("Run " + run)));
            awaitEnd(id);
        });
        return id;
    }

    private static AgainResult runAgain(Long id, ScrapeJobService.Crawler crawler) {
        var url = Tx.run(() -> {
            ScrapeJob job = ScrapeJob.findById(id);
            return job == null ? SITE : job.url;
        });
        return runAgain(id, url, crawler);
    }

    private static AgainResult runAgain(Long id, String url, ScrapeJobService.Crawler crawler) {
        return Tx.run(() -> ScrapeJobService.runAgainForTest(id, null, request(url), false, crawler, NO_TURN));
    }

    /** A row saved past the service, as nothing in JClaw does. */
    private static ScrapeJob row(Agent agent, String url) {
        var job = new ScrapeJob();
        job.agent = Agent.findById(agent.id);
        job.url = url;
        job.options = "{\"url\":\"%s\"}".formatted(url);
        job.state = ScrapeJob.State.CANCELLED;
        return job.save();
    }

    private static long scrapesOf(Agent agent) {
        return Tx.run(() -> ScrapeJob.count("agent.id = ?1", agent.id));
    }

    private static MoveResult move(Long id, int number, int to, long... seen) {
        return Tx.run(() -> ScrapeVersions.move(id, number, to, Arrays.stream(seen).boxed().toList()));
    }

    private static List<String> versions(Long id) {
        return Tx.run(() -> ScrapeVersions.inOrder(id).stream().map(v -> v.number + " " + v.state).toList());
    }

    private static int latest(Long id) {
        return Tx.run(() -> ScrapeVersions.latest(id).number);
    }

    private static int runNumber(Long id) {
        return Tx.run(() -> ScrapeJob.<ScrapeJob>findById(id).runNumber);
    }

    private static long pageCount(Long id, int number) {
        return Tx.run(() -> ScrapeJobPage.count("job.id = ?1 AND runNumber = ?2", id, number));
    }

    private static List<String> pageFiles(Long id, int number) {
        return Tx.run(() -> {
            List<ScrapeJobPage> pages = ScrapeJobPage.find("job.id = ?1 AND runNumber = ?2 ORDER BY pageIndex", id, number)
                    .fetch();
            return pages.stream().map(page -> page.file).toList();
        });
    }

    private static Path folder(Agent agent, String path) {
        return AgentService.workspacePath(agent.name).resolve(path);
    }

    private static List<String> awaitTold(Long chat, int count) {
        return AwaitFixture.await().atMost(WAIT).until(() -> Tx.run(() -> {
            List<Message> told = Message.find("conversation.id = ?1 AND messageKind = ?2 ORDER BY id", chat,
                    ScrapeJobService.MESSAGE_KIND_COMPLETE).fetch();
            return told.stream().map(message -> message.content).toList();
        }), told -> told.size() == count);
    }
}
